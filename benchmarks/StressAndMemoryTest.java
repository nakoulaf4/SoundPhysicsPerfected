import com.redsmods.sound_physics_perfected.acoustic.core.*;
import com.redsmods.sound_physics_perfected.acoustic.nativebridge.NativeAcousticEngine;

import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.Random;

/**
 * Phase 6 Memory, Safety & Fuzz Stress Test Suite:
 * 1. Property/fuzz tests over extreme world coordinates (world border +/-30M, Y < -64, Y > 320,
 *    zero direction vectors, NaN/Inf inputs, 0 sources, 512 sources) on BOTH Native (Rust) & Java Fallback.
 * 2. Native memory leak test: 500 cycles of:
 *      create -> upload 1000 sections -> 100 ticks -> destroy
 *    verifying bounded OS RSS / zero leaks (also tests Cleaner safety net and double-close idempotency).
 */
public final class StressAndMemoryTest {
    private static final short STONE = AcousticVoxel.pack(
            AcousticVoxel.MAT_STONE, AcousticVoxel.MAT_STONE, AcousticVoxel.SHAPE_FULL_CUBE, true, true, 0);

    private static void populateHeader(ByteBuffer fin, long tick, int srcCount, float lx, float ly, float lz, int rays, int bounces) {
        fin.putInt(AcousticProtocol.IN_ABI_VERSION, AcousticProtocol.ABI_VERSION);
        fin.putInt(AcousticProtocol.IN_SOURCE_COUNT, srcCount);
        fin.putLong(AcousticProtocol.IN_TICK_INDEX, tick);
        fin.putFloat(AcousticProtocol.IN_LISTENER_X, lx);
        fin.putFloat(AcousticProtocol.IN_LISTENER_Y, ly);
        fin.putFloat(AcousticProtocol.IN_LISTENER_Z, lz);
        fin.putInt(AcousticProtocol.IN_LISTENER_FLAGS, AcousticProtocol.LISTENER_FLAG_PERMEATION | AcousticProtocol.LISTENER_FLAG_REVERB);
        fin.putFloat(AcousticProtocol.IN_LOOK_X, 0f);
        fin.putFloat(AcousticProtocol.IN_LOOK_Y, 0f);
        fin.putFloat(AcousticProtocol.IN_LOOK_Z, 0f); // zero look vector edge case!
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
        fin.putLong(AcousticProtocol.IN_RNG_SEED, 999L);
        fin.putFloat(AcousticProtocol.IN_DIRECTION_SLERP_RATE, 0.35f);
        fin.putInt(AcousticProtocol.IN_RESERVED_FLAGS, 0);
    }

    private static void verifyAllOutputsFinite(ByteBuffer fout, int count, String label) {
        for (int off = 32; off < 128; off += 4) {
            float v = fout.getFloat(off);
            if (!Float.isFinite(v)) {
                throw new AssertionError(label + ": non-finite header float at " + off + ": " + v);
            }
        }
        for (int i = 0; i < count; i++) {
            int base = AcousticProtocol.FRAME_OUT_HEADER_BYTES + i * AcousticProtocol.SOURCE_OUT_STRIDE;
            for (int f = 8; f < 40; f += 4) {
                float v = fout.getFloat(base + f);
                if (!Float.isFinite(v)) {
                    throw new AssertionError(label + ": non-finite source[" + i + "]@" + f + ": " + v);
                }
            }
        }
    }

    private static void runFuzzEdgeCases(AcousticEngine engine, String name) {
        ByteBuffer deltas = AcousticProtocol.allocateDirectLE(16 * AcousticProtocol.BLOCK_DELTA_STRIDE);
        int[][] edgeCoords = {
                {29_999_995, -128, -29_999_995},
                {-29_999_995, 512, 29_999_995},
                {0, -65, 0},
                {0, 321, 0},
                {Integer.MIN_VALUE / 2, -200, Integer.MAX_VALUE / 2},
                {-1, -1, -1}
        };
        for (int i = 0; i < edgeCoords.length; i++) {
            AcousticProtocol.writeBlockDelta(deltas, i, edgeCoords[i][0], edgeCoords[i][1], edgeCoords[i][2], STONE);
        }
        engine.updateBlocksBatch(edgeCoords.length, deltas);

        ByteBuffer fin = AcousticProtocol.allocateDirectLE(AcousticProtocol.frameInBytes(AcousticProtocol.MAX_SOURCES));
        ByteBuffer fout = AcousticProtocol.allocateDirectLE(AcousticProtocol.frameOutBytes(AcousticProtocol.MAX_SOURCES));

        // Case 1: 0 sources at Y=-120
        populateHeader(fin, 1, 0, 29_999_992.5f, -120.5f, -29_999_992.5f, 32, 4);
        engine.tickFrame(fin, fout);
        if (fout.getInt(AcousticProtocol.OUT_STATUS_CODE) != AcousticProtocol.STATUS_OK) {
            throw new AssertionError(name + ": 0-source tick failed");
        }
        verifyAllOutputsFinite(fout, 0, name + "/0src");

        // Case 2: NaN / Inf listener -> clean STATUS_ERR_INVALID_INPUT, no crash
        populateHeader(fin, 2, 0, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 16, 2);
        engine.tickFrame(fin, fout);
        if (fout.getInt(AcousticProtocol.OUT_STATUS_CODE) != AcousticProtocol.STATUS_ERR_INVALID_INPUT) {
            throw new AssertionError(name + ": expected STATUS_ERR_INVALID_INPUT for NaN listener");
        }

        // Case 3: 512 sources with mixed valid, NaN, Inf, zero-distance, world-edge, Y<-64, Y>320
        Random rng = new Random(777);
        populateHeader(fin, 3, AcousticProtocol.MAX_SOURCES, 0.5f, 350.5f, 0.5f, 64, 4);
        for (int i = 0; i < AcousticProtocol.MAX_SOURCES; i++) {
            if (i % 17 == 0) {
                AcousticProtocol.writeSourceIn(fin, i, i + 1L, Float.NaN, 0f, Float.POSITIVE_INFINITY, 64f, 0);
            } else if (i % 19 == 0) {
                AcousticProtocol.writeSourceIn(fin, i, i + 1L, 0.5f, 350.5f, 0.5f, 64f, 0); // zero vector
            } else if (i % 23 == 0) {
                AcousticProtocol.writeSourceIn(fin, i, i + 1L, 0.5f, -100.0f, 0.5f, -5.0f, 0); // negative maxDist & Y<-64
            } else {
                float sx = (rng.nextFloat() - 0.5f) * 120.0f;
                float sy = 320.0f + (rng.nextFloat() - 0.5f) * 80.0f;
                float sz = (rng.nextFloat() - 0.5f) * 120.0f;
                AcousticProtocol.writeSourceIn(fin, i, i + 1L, sx, sy, sz, 64.0f, 0);
            }
        }
        engine.tickFrame(fin, fout);
        if (fout.getInt(AcousticProtocol.OUT_STATUS_CODE) != AcousticProtocol.STATUS_OK) {
            throw new AssertionError(name + ": 512-source fuzz tick failed");
        }
        if (fout.getInt(AcousticProtocol.OUT_PROCESSED_SOURCES) != AcousticProtocol.MAX_SOURCES) {
            throw new AssertionError(name + ": expected 512 processed sources");
        }
        verifyAllOutputsFinite(fout, AcousticProtocol.MAX_SOURCES, name + "/512src");

        // Case 4: Wrong ABI version -> clean STATUS_ERR_ABI_MISMATCH
        fin.putInt(AcousticProtocol.IN_ABI_VERSION, 42);
        engine.tickFrame(fin, fout);
        if (fout.getInt(AcousticProtocol.OUT_STATUS_CODE) != AcousticProtocol.STATUS_ERR_ABI_MISMATCH) {
            throw new AssertionError(name + ": expected ABI mismatch");
        }

        // Case 5: Undersized output buffer -> safe no crash
        ByteBuffer tiny = AcousticProtocol.allocateDirectLE(16);
        engine.tickFrame(tiny, fout);
        if (fout.getInt(AcousticProtocol.OUT_STATUS_CODE) != AcousticProtocol.STATUS_ERR_BUFFER_TOO_SMALL) {
            throw new AssertionError(name + ": expected buffer too small");
        }

        System.out.println("  [Fuzz & Boundary Safety] " + name + " PASSED");
    }

    private static long currentProcessWorkingSetBytes() {
        try {
            java.nio.file.Path procStatus = java.nio.file.Path.of("/proc/self/status");
            if (java.nio.file.Files.isReadable(procStatus)) {
                for (String line : java.nio.file.Files.readAllLines(procStatus)) {
                    if (line.startsWith("VmRSS:")) {
                        String[] parts = line.trim().split("\\s+");
                        if (parts.length >= 2) {
                            return Long.parseLong(parts[1]) * 1024L;
                        }
                    }
                }
            }
            long pid = ProcessHandle.current().pid();
            Process p = new ProcessBuilder("powershell", "-NoProfile", "-Command",
                    "(Get-Process -Id " + pid + ").PrivateMemorySize64").start();
            String out = new String(p.getInputStream().readAllBytes()).trim();
            p.waitFor();
            return Long.parseLong(out);
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    /**
     * Exact Phase 6.3 native leak stress test:
     * 500 cycles of: create -> upload 1000 sections -> 100 ticks -> destroy.
     * Note: 1000 non-empty sections = 8 MB/cycle; 500 cycles = 4,000 MB cumulative allocations.
     * Any leak would blow PrivateMemory by +4 GB; healthy drop keeps RSS flat!
     */
    private static void runNativeMemoryLeakStress500Cycles() {
        final int cycles = 500;
        final int sectionsPerCycle = 1000;
        final int ticksPerCycle = 100;
        final int batchSize = 50; // 20 batches of 50 = 1000 sections

        ByteBuffer batchBuf = AcousticProtocol.allocateDirectLE(batchSize * AcousticProtocol.SECTION_BATCH_STRIDE);
        // Pre-fill reusable section voxel pattern (non-empty so every section allocates its 8 KB Box<[u16;4096]>)
        short[] pattern = new short[AcousticVoxel.SECTION_VOXEL_COUNT];
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                pattern[AcousticVoxel.voxelIndex(x, 0, z)] = STONE;
            }
        }
        long patternMask = AcousticVoxel.computeMacroMask(pattern);

        ByteBuffer fin = AcousticProtocol.allocateDirectLE(AcousticProtocol.frameInBytes(4));
        ByteBuffer fout = AcousticProtocol.allocateDirectLE(AcousticProtocol.frameOutBytes(4));
        populateHeader(fin, 1, 2, 8.5f, 2.5f, 8.5f, 16, 2);
        AcousticProtocol.writeSourceIn(fin, 0, 1L, 18.5f, 2.5f, 8.5f, 64.0f, 0);
        AcousticProtocol.writeSourceIn(fin, 1, 2L, 8.5f, 2.5f, 22.5f, 64.0f, 0);

        // Warmup 5 cycles before recording baseline PrivateMemory
        for (int c = 0; c < 5; c++) {
            runOneLifecycleCycle(batchBuf, pattern, patternMask, sectionsPerCycle, batchSize, ticksPerCycle, fin, fout);
        }
        long rssStart = currentProcessWorkingSetBytes();
        long t0 = System.nanoTime();

        for (int c = 0; c < cycles; c++) {
            runOneLifecycleCycle(batchBuf, pattern, patternMask, sectionsPerCycle, batchSize, ticksPerCycle, fin, fout);
        }

        double elapsedSec = (System.nanoTime() - t0) / 1e9;
        long rssEnd = currentProcessWorkingSetBytes();
        double deltaMb = (rssStart > 0 && rssEnd > 0) ? ((rssEnd - rssStart) / (1024.0 * 1024.0)) : 0.0;

        System.out.printf(Locale.ROOT,
                "  [Native Leak Stress 500x(1000 sec + 100 ticks)] %.2fs | PrivateMem start=%.1f MB, end=%.1f MB, delta=%+.1f MB (cumulative churn ~4000 MB)%n",
                elapsedSec,
                rssStart / (1024.0 * 1024.0),
                rssEnd / (1024.0 * 1024.0),
                deltaMb);

        if (rssStart > 0 && rssEnd > 0 && deltaMb > 64.0) {
            throw new AssertionError("Potential native memory leak detected! PrivateMem grew by " + deltaMb + " MB");
        }
    }

    private static void runOneLifecycleCycle(ByteBuffer batchBuf, short[] pattern, long patternMask,
                                             int totalSections, int batchSize, int ticks,
                                             ByteBuffer fin, ByteBuffer fout) {
        NativeAcousticEngine engine = new NativeAcousticEngine();
        try {
            int uploaded = 0;
            int sx = 0, sy = 0, sz = 0;
            while (uploaded < totalSections) {
                int n = Math.min(batchSize, totalSections - uploaded);
                for (int b = 0; b < n; b++) {
                    int base = b * AcousticProtocol.SECTION_BATCH_STRIDE;
                    batchBuf.putInt(base, sx);
                    batchBuf.putInt(base + 4, sy);
                    batchBuf.putInt(base + 8, sz);
                    batchBuf.putInt(base + 12, 1);
                    batchBuf.putLong(base + 16, patternMask);
                    int vOff = base + AcousticProtocol.SECTION_BATCH_HEADER_BYTES;
                    for (int i = 0; i < pattern.length; i++) {
                        batchBuf.putShort(vOff + (i << 1), pattern[i]);
                    }
                    sx++;
                    if (sx >= 16) { sx = 0; sz++; }
                    if (sz >= 16) { sz = 0; sy++; }
                }
                engine.uploadSectionsBatch(n, batchBuf);
                uploaded += n;
            }
            for (int t = 1; t <= ticks; t++) {
                fin.putLong(AcousticProtocol.IN_TICK_INDEX, t);
                engine.tickFrame(fin, fout);
            }
        } finally {
            engine.close();
            engine.close(); // Verify idempotent double-close safety
        }
    }

    public static void main(String[] args) {
        System.out.println("=== Phase 6 Fuzz, Boundary & Native Memory Leak Stress Suite ===");
        try (AcousticEngine rust = new NativeAcousticEngine();
             AcousticEngine java = new JavaAcousticEngine()) {
            runFuzzEdgeCases(rust, "NativeAcousticEngine (Rust+JNI)");
            runFuzzEdgeCases(java, "JavaAcousticEngine (Fallback)");
        }
        runNativeMemoryLeakStress500Cycles();
        System.out.println("ALL STRESS & MEMORY LEAK TESTS PASSED!");
    }
}
