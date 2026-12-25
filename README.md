# Unbound Sound Physics

Client-side acoustic raytracing mod for Minecraft with a native Rust + JNI SIMD core (`spp-native`) and a matching zero-allocation Java fallback.

## What It Does

Unbound Sound Physics simulates block occlusion, multi-bounce reverberation, doorway sound redirection, air absorption, and underwater filtering in real time on a read-only voxel snapshot of loaded chunks.

- **4-bus OpenAL Soft EFX reverb**: requests 4 auxiliary sends (`ALC_MAX_AUXILIARY_SENDS = 4`) driving four decay bands (`0.15s`, `0.55s`, `1.68s`, `4.142s`) calibrated per material (stone/deepslate/basalt ring out, wood stays warm, wool/moss/leaves damp reverb). Includes the OpenAL Soft 1.22.0–1.23.1 `AL_REFERENCE_DISTANCE` workaround required on Minecraft 1.21.1.
- **Zero-latency playback evaluation**: physics runs directly in `Channel.play()` before the first audio sample plays, so short sounds (footsteps, mining, doors, hits) get occlusion and reverb immediately. Long and moving sounds update periodically on the audio thread.
- **9-ray occlusion variation**: casts a center ray plus 8 corner-jittered rays with an immediate early-out when the direct path is clear (`occ == 0`). Block sounds use a `0.49` variation floor so breaking blocks does not self-occlude.
- **Per-source multi-bounce raytracing and shared airspace**: traces 32 Fibonacci-sphere rays × 4 bounces per source through a `16×16×16` toroidal section grid with two-level empty-space skipping (`16×16×16` sections → `4×4×4` bitmask macro-cells → analytical voxel/slab DDA). Bounce hits with line-of-sight to the listener preserve reverb brightness through doorways and redirect apparent 3D sound direction around corners with slerp damping.
- **Zero-copy Rust + JNI core + Java fallback**: communicates over preallocated Little-Endian `DirectByteBuffer`s (no `GetPrimitiveArrayCritical`, zero heap allocations in the hot loop). Runtime dispatch selects AVX2+FMA, 4-wide SIMD (SSE2/NEON), or scalar Rust, falling back automatically to an identical pure-Java engine (`maxAbsDiff <= 1e-4`).
- **Thread-safe world access**: the acoustic engine never reads `ClientLevel` or `BlockState` off-thread; the client thread only pushes chunk section and block deltas into a lock-free queue.

## Downloads and Compatibility

Each release provides one **universal JAR** per Minecraft version that works on all supported loaders for that version:

| Minecraft | Loaders (single universal JAR) |
| :--- | :--- |
| `1.20.1` | Fabric, Forge |
| `1.21.1` | Fabric, NeoForge |
| `1.21.3` | Fabric, NeoForge |
| `1.21.6` | Fabric, NeoForge |
| `1.21.9` | Fabric, NeoForge |

- **Requirements**: Java 17 or 21 (no JVM flags required).
- **Optional dependencies**: YetAnotherConfigLib (YACL) for the in-game config screen; without YACL, the mod runs standalone using `config/UnboundSoundPhysics.json`. Simple Voice Chat is supported when installed.
- **Bundled native libraries**: every universal JAR ships compiled binaries for `windows-x86_64`, `linux-x86_64`, `linux-aarch64`, `macos-aarch64`, and `macos-x86_64` with SHA-256 cached extraction.

Download from [GitHub Releases](https://github.com/nakoulaf4/UnboundSoundPhysics/releases) and drop the universal JAR for your Minecraft version into `mods/`.

## Commands and Diagnostics

- `/usp status` — active backend, last evaluation time, loaded sections, cache hit rate, aux bus count, and room RT60.
- `/usp backend <auto|native|java>` — switch between Rust+JNI and the pure-Java fallback at runtime.
- `/usp overlay` — toggle the F3 debug line (`[USP] Rust AVX2+FMA | ...`).
- `/usp reload` — reinitialize the acoustic engine and reload chunk snapshots.

## Benchmarks

Measured on JDK 21 (`windows-x86_64`, Rust AVX2+FMA, 32 source rays × 4 bounces + 9-ray occlusion + shared airspace):

| Scenario | Rust + JNI | Java Fallback | Hot-Loop Alloc |
| :--- | ---: | ---: | ---: |
| Single sound cold evaluation (`Channel.play`) | `~34.7 us` | `~42.3 us` | `0 B` |
| Single sound (`2x2x2` spatial cache hit) | `< 1.0 us` | `< 1.0 us` | `0 B` |
| Open field (64×4 listener, 16 sources) | `86.8 us` | `109.5 us` | `0 B/tick` |
| Cave + 6-block wall (64×4 listener, 16 sources) | `144.3 us` | `194.6 us` | `0 B/tick` |
| 64-mob farm in 4×4 pen (64 sources) | `40.1 us` | `52.3 us` | `0 B/tick` |
| Section baking (`4096` voxels + `u64` mask) | — | `2.68 us/sec` | `0 B/sec` |

Rust vs. Java output parity across all 6 deterministic scenes (open field, stone box, 90° corridor, half-slab wall, doorway wall, 64-mob farm): `maxAbsDiff = 9.54e-7`. Native leak stress test (`500` cycles × `1000` sections × `100` ticks, ~4 GB churn): `-0.2 MB` RSS delta.

## Building from Source

Requires Rust (stable), JDK 21, and Python 3 (for universal JAR packaging).

```bash
# Run Rust unit tests and clippy
cargo test --manifest-path native/spp-native/Cargo.toml
cargo clippy --manifest-path native/spp-native/Cargo.toml --all-targets -- -D warnings

# Build the native library for the host platform and all Stonecutter mod targets
./gradlew build

# Package universal multi-loader JARs into dist-universal/
python3 scripts/package_universal.py --versions-dir versions --out-dir dist-universal
```

## License and Credits

Licensed under the [MIT License](LICENSE).

Forked from [Sound Physics Perfected](https://github.com/FalseMSP/SoundPhysicsPerfected) (RedLife, Souldbminer, Tellinq). Acoustic modeling incorporates 4-bus EFX reverb, 9-ray occlusion variation, and shared-airspace redirection concepts from [Sound Physics Remastered](https://github.com/henkelmax/sound-physics-remastered) (henkelmax, Sonic Ether) and Vercidium's sound raytracing research. Translations by vrdons (`tr_tr`), tankplanelaserkoala (`ko_kr`), and nakoulaf4 (`ru_ru`).
