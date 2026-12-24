import com.redsmods.sound_physics_perfected.acoustic.core.*;
import com.redsmods.sound_physics_perfected.acoustic.nativebridge.NativeAcousticEngine;
import com.sun.management.ThreadMXBean;

import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.util.*;

/**
 * Head-to-head comparative benchmark measuring:
 *   1. Original SPP (synthetic faithful model)
 *   2. New Pure-Java Zero-Allocation Fallback (JavaAcousticEngine)
 *   3. New Rust + JNI SIMD Core (NativeAcousticEngine)
 * across Scenarios A, B, C, the target 64 rays x 4 bounces + 64 sources benchmark,
 * plus 16x16x16 section baking throughput and exact TLAB GC allocations per tick.
 */
public final class ComparativeBenchmark {
    private static final short STONE = AcousticVoxel.pack(
            AcousticVoxel.MAT_STONE, AcousticVoxel.MAT_STONE, AcousticVoxel.SHAPE_FULL_CUBE, true, true, 0);
    private static final short WOOD = AcousticVoxel.pack(
            AcousticVoxel.MAT_WOOD, AcousticVoxel.MAT_WOOD, AcousticVoxel.SHAPE_FULL_CUBE, true, true, 0);

    record BlockEdit(int x, int y, int z, short packed) {}
    record Src(long id, float x, float y, float z, float maxDist) {}

    private static void uploadWorld(AcousticEngine engine, List<BlockEdit> blocks) {
        int chunk = 1024;
        ByteBuffer buf = AcousticProtocol.allocateDirectLE(chunk * AcousticProtocol.BLOCK_DELTA_STRIDE);
        int i = 0;
        while (i < blocks.size()) {
            int n = Math.min(chunk, blocks.size() - i);
            for (int j = 0; j < n; j++) {
                BlockEdit b = blocks.get(i + j);
                AcousticProtocol.writeBlockDelta(buf, j, b.x, b.y, b.z, b.packed);
            }
            engine.updateBlocksBatch(n, buf);
            i += n;
        }
    }

    private static ByteBuffer buildFrameIn(float lx, float ly, float lz, int rays, int bounces, List<Src> sources, int reservedFlags) {
        ByteBuffer fin = AcousticProtocol.allocateDirectLE(AcousticProtocol.frameInBytes(Math.max(1, sources.size())));
        fin.putInt(AcousticProtocol.IN_ABI_VERSION, AcousticProtocol.ABI_VERSION);
        fin.putInt(AcousticProtocol.IN_SOURCE_COUNT, sources.size());
        fin.putLong(AcousticProtocol.IN_TICK_INDEX, 1L);
        fin.putFloat(AcousticProtocol.IN_LISTENER_X, lx);
        fin.putFloat(AcousticProtocol.IN_LISTENER_Y, ly);
        fin.putFloat(AcousticProtocol.IN_LISTENER_Z, lz);
        fin.putInt(AcousticProtocol.IN_LISTENER_FLAGS, AcousticProtocol.LISTENER_FLAG_PERMEATION | AcousticProtocol.LISTENER_FLAG_REVERB);
        fin.putFloat(AcousticProtocol.IN_LOOK_Z, 1.0f);
        fin.putFloat(AcousticProtocol.IN_MAX_RAY_DIST, 64.0f);
        fin.putInt(AcousticProtocol.IN_RAYS_PER_TICK, rays);
        fin.putInt(AcousticProtocol.IN_MAX_BOUNCES, bounces);
        fin.putFloat(AcousticProtocol.IN_BOUNCE_ENERGY_RETAIN, 0.9f);
        fin.putFloat(AcousticProtocol.IN_PERMEATION_ABSORPTION, 0.4f);
        fin.putFloat(AcousticProtocol.IN_MAX_BLOCKS_PERMEATED, 6.0f);
        fin.putFloat(AcousticProtocol.IN_EMA_ALPHA, 0.25f);
        fin.putFloat(AcousticProtocol.IN_CACHE_TTL_TICKS, 5.0f);
        fin.putFloat(AcousticProtocol.IN_LOCAL_PROBE_TTL_TICKS, 10.0f);
        fin.putFloat(AcousticProtocol.IN_GLOBAL_REVERB_INTENSITY, 2.0f);
        fin.putFloat(AcousticProtocol.IN_INDOOR_BIAS, 2.0f);
        fin.putFloat(AcousticProtocol.IN_OUTDOOR_BIAS, 0.2f);
        fin.putFloat(AcousticProtocol.IN_AIR_ABSORPTION_RATE, 0.003f);
        fin.putFloat(AcousticProtocol.IN_SOUND_SPEED, 343.0f);
        fin.putFloat(AcousticProtocol.IN_RT60_SABINE_CONSTANT, 0.161f);
        fin.putFloat(AcousticProtocol.IN_MAX_OVERALL_GAIN, 1.0f);
        fin.putFloat(AcousticProtocol.IN_SEND_FILTER_HF_REDUCTION, 0.7f);
        fin.putLong(AcousticProtocol.IN_RNG_SEED, 42L);
        fin.putFloat(AcousticProtocol.IN_DIRECTION_SLERP_RATE, 0.35f);
        fin.putInt(AcousticProtocol.IN_RESERVED_FLAGS, reservedFlags);
        for (int i = 0; i < sources.size(); i++) {
            Src s = sources.get(i);
            AcousticProtocol.writeSourceIn(fin, i, s.id, s.x, s.y, s.z, s.maxDist, 0);
        }
        return fin;
    }

    private static void benchEngine(String label, AcousticEngine engine, List<BlockEdit> blocks,
                                    float lx, float ly, float lz, int rays, int bounces,
                                    List<Src> sources, int reservedFlags, int warmup, int iters) {
        uploadWorld(engine, blocks);
        ByteBuffer fin = buildFrameIn(lx, ly, lz, rays, bounces, sources, reservedFlags);
        ByteBuffer fout = AcousticProtocol.allocateDirectLE(AcousticProtocol.frameOutBytes(Math.max(1, sources.size())));

        for (int i = 0; i < warmup; i++) {
            fin.putLong(AcousticProtocol.IN_TICK_INDEX, i + 1L);
            engine.tickFrame(fin, fout);
        }

        ThreadMXBean mx = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        long tid = Thread.currentThread().threadId();
        long[] timesNs = new long[iters];
        long b0 = mx.getThreadAllocatedBytes(tid);
        for (int i = 0; i < iters; i++) {
            fin.putLong(AcousticProtocol.IN_TICK_INDEX, warmup + i + 1L);
            long t0 = System.nanoTime();
            engine.tickFrame(fin, fout);
            timesNs[i] = System.nanoTime() - t0;
        }
        long allocBytes = (mx.getThreadAllocatedBytes(tid) - b0) / iters;

        Arrays.sort(timesNs);
        double sum = 0;
        for (long t : timesNs) sum += t;
        double meanUs = (sum / iters) / 1000.0;
        double p99Us = timesNs[(int) Math.min(iters - 1, Math.ceil(iters * 0.99) - 1)] / 1000.0;
        int hits = fout.getInt(AcousticProtocol.OUT_CACHE_HITS);
        int misses = fout.getInt(AcousticProtocol.OUT_CACHE_MISSES);
        double hitPct = (hits + misses) > 0 ? (100.0 * hits / (hits + misses)) : 100.0;

        System.out.printf(Locale.ROOT,
                "%-48s | mean: %7.1f us | p99: %7.1f us | alloc: %4d B/tick | cache: %5.1f%%%n",
                label, meanUs, p99Us, allocBytes, hitPct);
    }

    private static void benchSectionBaking() {
        // Simulates palette-translated 4096-voxel section baking + macroMask computation (zero allocations)
        short[] paletteLut = new short[16];
        paletteLut[0] = AcousticVoxel.AIR;
        for (int i = 1; i < 16; i++) paletteLut[i] = STONE;
        int[] unpackedIds = new int[AcousticVoxel.SECTION_VOXEL_COUNT];
        for (int i = 0; i < unpackedIds.length; i++) {
            unpackedIds[i] = (i < 1024) ? (1 + (i & 7)) : 0; // realistic 25% terrain section
        }
        long[] macroBitLut = new long[AcousticVoxel.SECTION_VOXEL_COUNT];
        for (int y = 0; y < 16; y++)
            for (int z = 0; z < 16; z++)
                for (int x = 0; x < 16; x++)
                    macroBitLut[AcousticVoxel.voxelIndex(x, y, z)] = 1L << AcousticVoxel.macroBitIndex(x, y, z);

        short[] outVoxels = new short[AcousticVoxel.SECTION_VOXEL_COUNT];
        long sink = 0;
        for (int w = 0; w < 5000; w++) {
            long m = 0L;
            for (int i = 0; i < 4096; i++) {
                short v = paletteLut[unpackedIds[i]];
                outVoxels[i] = v;
                if (v != 0) m |= macroBitLut[i];
            }
            sink ^= m;
        }

        ThreadMXBean mx = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        long tid = Thread.currentThread().threadId();
        int iters = 20_000;
        long b0 = mx.getThreadAllocatedBytes(tid);
        long t0 = System.nanoTime();
        for (int it = 0; it < iters; it++) {
            long m = 0L;
            for (int i = 0; i < 4096; i++) {
                short v = paletteLut[unpackedIds[i]];
                outVoxels[i] = v;
                if (v != 0) m |= macroBitLut[i];
            }
            sink ^= m;
        }
        double usPerSection = ((System.nanoTime() - t0) / 1000.0) / iters;
        long allocBytes = (mx.getThreadAllocatedBytes(tid) - b0) / iters;
        System.out.printf(Locale.ROOT,
                "%-48s | mean: %7.2f us/section | alloc: %d B/section [sink=%d]%n",
                "Palette Section Baking (4096 voxels + macroMask)", usPerSection, allocBytes, sink);
    }

    public static void main(String[] args) {
        // Build identical Scenarios A, B, C as OriginalSppBaseline
        List<BlockEdit> bA = new ArrayList<>();
        for (int x = -70; x <= 70; x++) for (int z = -70; z <= 70; z++) bA.add(new BlockEdit(x, 0, z, STONE));
        List<Src> sA = new ArrayList<>();
        Random rA = new Random(42);
        for (int i = 0; i < 16; i++) {
            double ang = (2.0 * Math.PI * i) / 16.0;
            double dist = 8.0 + (i % 4) * 16.0;
            sA.add(new Src(i + 1L, (float) (Math.cos(ang) * dist), 1.5f + rA.nextFloat(), (float) (Math.sin(ang) * dist), 64.0f));
        }

        List<BlockEdit> bB = new ArrayList<>();
        for (int x = -18; x <= 18; x++) for (int y = -2; y <= 14; y++) for (int z = -14; z <= 14; z++) {
            boolean inside = x >= -14 && x <= 14 && y >= 1 && y <= 10 && z >= -10 && z <= 10;
            boolean wall = x >= 3 && x <= 8 && y >= 1 && y <= 10 && z >= -10 && z <= 10;
            if (!inside || wall) bB.add(new BlockEdit(x, y, z, STONE));
        }
        List<Src> sB = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            float z = -8.0f + (i % 8) * 2.2f;
            float x = (i < 8) ? 11.0f : 12.5f;
            sB.add(new Src(i + 1L, x, 2.0f + (i % 3), z, 64.0f));
        }

        List<BlockEdit> bC = new ArrayList<>();
        for (int x = -40; x <= 40; x++) for (int z = -40; z <= 40; z++) bC.add(new BlockEdit(x, 0, z, STONE));
        for (int x = 10; x <= 14; x++) { bC.add(new BlockEdit(x, 1, -2, WOOD)); bC.add(new BlockEdit(x, 1, 2, WOOD)); }
        for (int z = -2; z <= 2; z++) { bC.add(new BlockEdit(10, 1, z, WOOD)); bC.add(new BlockEdit(14, 1, z, WOOD)); }
        List<Src> sC = new ArrayList<>();
        Random rC = new Random(1337);
        for (int i = 0; i < 64; i++) {
            sC.add(new Src(i + 1L, 10.5f + rC.nextFloat() * 3.0f, 1.2f + rC.nextFloat() * 0.8f, -1.5f + rC.nextFloat() * 3.0f, 64.0f));
        }

        // Scenario D: Worst-case 64 rays x 4 bounces + 64 spatially spread sources (no pen clustering, cave+wall)
        List<Src> sSpread64 = new ArrayList<>();
        for (int i = 0; i < 64; i++) {
            float z = -9.0f + (i % 16) * 1.15f;
            float x = 9.5f + (i / 16) * 1.2f;
            float y = 2.0f + ((i / 4) % 4) * 1.5f;
            sSpread64.add(new Src(i + 1L, x, y, z, 64.0f));
        }

        System.out.println("=== Comparative Benchmark: Java Fallback vs Rust+JNI (64 rays x 4 bounces) ===");
        System.out.println("--- Pure-Java Zero-Allocation Fallback ---");
        try (AcousticEngine jA = new JavaAcousticEngine();
             AcousticEngine jB = new JavaAcousticEngine();
             AcousticEngine jC = new JavaAcousticEngine();
             AcousticEngine jD = new JavaAcousticEngine();
             AcousticEngine jCold = new JavaAcousticEngine()) {
            benchEngine("Java | Scen A: Open Field (64x4, 16 src)", jA, bA, 0f, 2.62f, 0f, 64, 4, sA, 0, 200, 1000);
            benchEngine("Java | Scen B: Cave+6blk Wall (64x4, 16 src)", jB, bB, 0f, 2.62f, 0f, 64, 4, sB, 0, 200, 1000);
            benchEngine("Java | Scen C: 64-Mob Farm 4x4 (64x4, 64 src)", jC, bC, 0f, 2.62f, 0f, 64, 4, sC, 0, 200, 1000);
            benchEngine("Java | Scen D: Cave+Wall 64 spread (cached)", jD, bB, 0f, 2.62f, 0f, 64, 4, sSpread64, 0, 200, 1000);
            benchEngine("Java | Scen D-COLD: 64 spread (NO CACHE)", jCold, bB, 0f, 2.62f, 0f, 64, 4, sSpread64, AcousticProtocol.ENGINE_FLAG_DISABLE_CACHE, 50, 300);
        }

        System.out.println("--- Rust + JNI (Zero-Copy DirectByteBuffer) ---");
        try (AcousticEngine nA = new NativeAcousticEngine();
             AcousticEngine nB = new NativeAcousticEngine();
             AcousticEngine nC = new NativeAcousticEngine();
             AcousticEngine nD = new NativeAcousticEngine();
             AcousticEngine nCold = new NativeAcousticEngine()) {
            System.out.println("Active Native Tier: " + nA.getBackendName());
            benchEngine("Rust | Scen A: Open Field (64x4, 16 src)", nA, bA, 0f, 2.62f, 0f, 64, 4, sA, 0, 200, 1000);
            benchEngine("Rust | Scen B: Cave+6blk Wall (64x4, 16 src)", nB, bB, 0f, 2.62f, 0f, 64, 4, sB, 0, 200, 1000);
            benchEngine("Rust | Scen C: 64-Mob Farm 4x4 (64x4, 64 src)", nC, bC, 0f, 2.62f, 0f, 64, 4, sC, 0, 200, 1000);
            benchEngine("Rust | Scen D: Cave+Wall 64 spread (cached)", nD, bB, 0f, 2.62f, 0f, 64, 4, sSpread64, 0, 200, 1000);
            benchEngine("Rust | Scen D-COLD: 64 spread (NO CACHE)", nCold, bB, 0f, 2.62f, 0f, 64, 4, sSpread64, AcousticProtocol.ENGINE_FLAG_DISABLE_CACHE, 50, 300);
        }

        System.out.println("--- Section Baking Throughput ---");
        benchSectionBaking();
    }
}
