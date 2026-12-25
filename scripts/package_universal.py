#!/usr/bin/env python3
"""
Packages Stonecutter per-loader mod JARs into universal multi-loader JARs (one per Minecraft version).

Each universal JAR is a standard Jar-in-Jar container understood natively by:
  - Fabric / Quilt: reads root `fabric.mod.json` -> loads nested `META-INF/jars/*-fabric.jar`
  - NeoForge (1.21.x) / Forge (1.20.1): reads `META-INF/MANIFEST.MF` (`FMLModType: GAMELIBRARY`)
    and `META-INF/jarjar/metadata.json` -> loads nested `META-INF/jars/*-neoforge.jar` or `*-forge.jar`
"""

from __future__ import annotations

import argparse
import json
import re
import sys
import zipfile
from pathlib import Path

EXPECTED_NATIVES = (
    "natives/windows-x86_64/spp_native.dll",
    "natives/linux-x86_64/libspp_native.so",
    "natives/linux-aarch64/libspp_native.so",
    "natives/macos-aarch64/libspp_native.dylib",
    "natives/macos-x86_64/libspp_native.dylib",
)

JAR_NAME_RE = re.compile(
    r"^(?P<mod_id>[a-z0-9_]+)-(?P<mod_ver>[0-9A-Za-z._-]+)\+(?P<mc_ver>[0-9.]+)-(?P<loader>fabric|neoforge|forge)\.jar$"
)


def find_loader_jars(versions_dir: Path) -> dict[str, dict[str, tuple[str, str, Path]]]:
    grouped: dict[str, dict[str, tuple[str, str, Path]]] = {}
    for jar_path in sorted(versions_dir.glob("*/build/libs/*.jar")):
        name = jar_path.name
        if name.endswith(("-dev.jar", "-sources.jar", "-dev-shadow.jar")):
            continue
        m = JAR_NAME_RE.match(name)
        if not m:
            continue
        mod_id = m.group("mod_id")
        mod_ver = m.group("mod_ver")
        mc_ver = m.group("mc_ver")
        loader = m.group("loader")
        grouped.setdefault(mc_ver, {})[loader] = (mod_id, mod_ver, jar_path)
    return grouped


def verify_natives(jar_path: Path) -> None:
    with zipfile.ZipFile(jar_path, "r") as zf:
        names = set(zf.namelist())
    missing = [n for n in EXPECTED_NATIVES if n not in names]
    if missing:
        raise RuntimeError(f"{jar_path.name} is missing native binaries: {missing}")


def build_universal_jar(
    mc_ver: str,
    loaders: dict[str, tuple[str, str, Path]],
    out_dir: Path,
    check_natives: bool,
) -> Path:
    if "fabric" not in loaders:
        raise RuntimeError(f"Missing fabric JAR for Minecraft {mc_ver}")
    fml_loader = "neoforge" if "neoforge" in loaders else ("forge" if "forge" in loaders else None)
    if fml_loader is None:
        raise RuntimeError(f"Missing neoforge/forge JAR for Minecraft {mc_ver}")

    mod_id, mod_ver, fabric_jar = loaders["fabric"]
    _, _, fml_jar = loaders[fml_loader]

    if check_natives:
        verify_natives(fabric_jar)
        verify_natives(fml_jar)

    fabric_inner = f"META-INF/jars/{fabric_jar.name}"
    fml_inner = f"META-INF/jars/{fml_jar.name}"

    manifest = (
        "Manifest-Version: 1.0\r\n"
        "FMLModType: GAMELIBRARY\r\n"
        f"Automatic-Module-Name: {mod_id}_universal\r\n"
        "Implementation-Title: Unbound Sound Physics Universal\r\n"
        f"Implementation-Version: {mod_ver}\r\n"
        "\r\n"
    )

    jarjar_metadata = {
        "jars": [
            {
                "identifier": {
                    "group": "com.redsmods.sound_physics_perfected",
                    "artifact": f"{mod_id}-{fml_loader}",
                },
                "version": {
                    "range": f"[{mod_ver},)",
                    "artifactVersion": mod_ver,
                },
                "path": fml_inner,
            }
        ]
    }

    fabric_mod_json = {
        "schemaVersion": 1,
        "id": f"{mod_id}_universal",
        "version": mod_ver,
        "name": "Unbound Sound Physics (Universal)",
        "description": "Universal multi-loader container for Unbound Sound Physics.",
        "authors": ["nakoulaf4"],
        "license": "MIT",
        "environment": "client",
        "custom": {
            "modmenu": {
                "badges": ["library"],
                "parent": mod_id,
            }
        },
        "jars": [{"file": fabric_inner}],
    }

    out_dir.mkdir(parents=True, exist_ok=True)
    out_path = out_dir / f"{mod_id}-{mod_ver}+{mc_ver}-universal.jar"

    with zipfile.ZipFile(out_path, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as zout:
        zout.writestr("META-INF/MANIFEST.MF", manifest.encode("utf-8"))
        zout.writestr(
            "META-INF/jarjar/metadata.json",
            (json.dumps(jarjar_metadata, indent=2) + "\n").encode("utf-8"),
        )
        zout.writestr(
            "fabric.mod.json",
            (json.dumps(fabric_mod_json, indent=2) + "\n").encode("utf-8"),
        )
        # Store inner JARs uncompressed so modloaders can mount them via ZipFS/JarInJar with zero extra decompression overhead
        zout.write(fabric_jar, arcname=fabric_inner, compress_type=zipfile.ZIP_STORED)
        zout.write(fml_jar, arcname=fml_inner, compress_type=zipfile.ZIP_STORED)

    return out_path


def main() -> int:
    parser = argparse.ArgumentParser(description="Package universal multi-loader Minecraft mod JARs.")
    parser.add_argument("--versions-dir", type=Path, default=Path("versions"))
    parser.add_argument("--out-dir", type=Path, default=Path("dist-universal"))
    parser.add_argument("--verify-natives", action="store_true")
    parser.add_argument("--expected-count", type=int, default=0)
    args = parser.parse_args()

    grouped = find_loader_jars(args.versions_dir)
    if not grouped:
        print(f"No built loader JARs found under {args.versions_dir}", file=sys.stderr)
        return 1

    outputs: list[Path] = []
    for mc_ver in sorted(grouped.keys()):
        loaders = grouped[mc_ver]
        out_jar = build_universal_jar(mc_ver, loaders, args.out_dir, args.verify_natives)
        loader_list = " + ".join(sorted(loaders.keys()))
        size_mb = out_jar.stat().st_size / (1024.0 * 1024.0)
        print(f"Built {out_jar.name} ({loader_list}, {size_mb:.2f} MB)")
        outputs.append(out_jar)

    if args.expected_count > 0 and len(outputs) != args.expected_count:
        print(
            f"Expected {args.expected_count} universal JARs, produced {len(outputs)}",
            file=sys.stderr,
        )
        return 1

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
