import com.redsmods.sound_physics_perfected.acoustic.core.*;
import com.redsmods.sound_physics_perfected.acoustic.nativebridge.NativeAcousticEngine;
import com.sun.management.ThreadMXBean;

import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Deterministic Golden Parity + Zero-Allocation Verification Suite comparing NativeAcousticEngine (Rust AVX2)
 * against JavaAcousticEngine (Pure Java 17 fallback) across 6 canonical acoustic scenes:
 *   1. Open Field
 *   2. Stone Box 10x10x10
 *   3. 90-Degree Corridor
 *   4. Half-Slab Wall (Bottom & Top Slabs)
 *   5. Wall with Doorway Opening
 *   6. 64-Source Mob Farm in 4x4 Pen
 *
 * Asserts float output parity <= 1e-4 on every reverb & per-source field and 0 bytes allocated in hot loop.
 */
public final class ParityAndZeroAllocTest {
    private static final float TOLERANCE = 1.0e-4f;
    private static final short STONE = AcousticVoxel.pack(
            AcousticVoxel.MAT_STONE, AcousticVoxel.MAT_STONE, AcousticVoxel.SHAPE_FULL_CUBE, true, true, 0);
    private static final short WOOD = AcousticVoxel.pack(
            AcousticVoxel.MAT_WOOD, AcousticVoxel.MAT_WOOD, AcousticVoxel.SHAPE_FULL_CUBE, true, true, 0);
    private static final short WOOL = AcousticVoxel.pack(
            AcousticVoxel.MAT_WOOL, AcousticVoxel.MAT_WOOL, AcousticVoxel.SHAPE_FULL_CUBE, true, true, 1);
    private static final short BOT_SLAB = AcousticVoxel.pack(
            AcousticVoxel.MAT_STONE, AcousticVoxel.MAT_STONE, AcousticVoxel.SHAPE_BOTTOM_SLAB, true, true, 0);
    private static final short TOP_SLAB = AcousticVoxel.pack(
            AcousticVoxel.MAT_STONE, AcousticVoxel.MAT_STONE, AcousticVoxel.SHAPE_TOP_SLAB, true, true, 0);
    private static final short DOOR_PANE = AcousticVoxel.pack(
            AcousticVoxel.MAT_WOOD, AcousticVoxel.MAT_WOOD, AcousticVoxel.SHAPE_THIN_PANE, true, true, 0);

    record BlockEdit(int x, int y, int z, short packed) {}
    record Src(long id, float x, float y, float z, float maxDist) {}

    private static void applyBlocks(AcousticEngine a, AcousticEngine b, List<BlockEdit> edits) {
        if (edits.isEmpty()) return;
        ByteBuffer buf = AcousticProtocol.allocateDirectLE(edits.size() * AcousticProtocol.BLOCK_DELTA_STRIDE);
        for (int i = 0; i < edits.size(); i++) {
            BlockEdit e = edits.get(i);
            AcousticProtocol.writeBlockDelta(buf, i, e.x, e.y, e.z, e.packed);
        }
        a.updateBlocksBatch(edits.size(), buf);
        b.updateBlocksBatch(edits.size(), buf);
    }

    private static ByteBuffer buildFrameIn(long tick, float lx, float ly, float lz, List<Src> sources, int reservedFlags) {
        ByteBuffer fin = AcousticProtocol.allocateDirectLE(AcousticProtocol.frameInBytes(Math.max(1, sources.size())));
        fin.putInt(AcousticProtocol.IN_ABI_VERSION, AcousticProtocol.ABI_VERSION);
        fin.putInt(AcousticProtocol.IN_SOURCE_COUNT, sources.size());
        fin.putLong(AcousticProtocol.IN_TICK_INDEX, tick);
        fin.putFloat(AcousticProtocol.IN_LISTENER_X, lx);
        fin.putFloat(AcousticProtocol.IN_LISTENER_Y, ly);
        fin.putFloat(AcousticProtocol.IN_LISTENER_Z, lz);
        fin.putInt(AcousticProtocol.IN_LISTENER_FLAGS, AcousticProtocol.LISTENER_FLAG_PERMEATION | AcousticProtocol.LISTENER_FLAG_REVERB);
        fin.putFloat(AcousticProtocol.IN_LOOK_X, 0f);
        fin.putFloat(AcousticProtocol.IN_LOOK_Y, 0f);
        fin.putFloat(AcousticProtocol.IN_LOOK_Z, 1f);
        fin.putFloat(AcousticProtocol.IN_MAX_RAY_DIST, 64.0f);
        fin.putInt(AcousticProtocol.IN_RAYS_PER_TICK, 32);
        fin.putInt(AcousticProtocol.IN_MAX_BOUNCES, 4);
        fin.putFloat(AcousticProtocol.IN_BLOCK_ABSORPTION, 1.0f);
        fin.putFloat(AcousticProtocol.IN_OCCLUSION_VARIATION, 0.35f);
        fin.putFloat(AcousticProtocol.IN_MAX_OCCLUSION, 64.0f);
        fin.putFloat(AcousticProtocol.IN_EMA_ALPHA, 0.25f);
        fin.putFloat(AcousticProtocol.IN_CACHE_TTL_TICKS, 5.0f);
        fin.putFloat(AcousticProtocol.IN_REVERB_DISTANCE, 1.5f);
        fin.putFloat(AcousticProtocol.IN_GLOBAL_REVERB_INTENSITY, 1.0f);
        fin.putFloat(AcousticProtocol.IN_REVERB_ATTENUATION_DIST, 0.0f);
        fin.putFloat(AcousticProtocol.IN_UNDERWATER_FILTER, 0.9f);
        fin.putFloat(AcousticProtocol.IN_NON_FULL_OCCLUSION_FACTOR, 0.25f);
        fin.putFloat(AcousticProtocol.IN_SOUND_SPEED, 343.0f);
        fin.putFloat(AcousticProtocol.IN_RT60_SABINE_CONSTANT, 0.161f);
        fin.putInt(AcousticProtocol.IN_SOURCE_RAYS, 32);
        fin.putInt(AcousticProtocol.IN_SOURCE_BOUNCES, 4);
        fin.putLong(AcousticProtocol.IN_RNG_SEED, 202604L);
        fin.putFloat(AcousticProtocol.IN_DIRECTION_SLERP_RATE, 0.35f);
        fin.putInt(AcousticProtocol.IN_RESERVED_FLAGS, reservedFlags);

        for (int i = 0; i < sources.size(); i++) {
            Src s = sources.get(i);
            AcousticProtocol.writeSourceIn(fin, i, s.id, s.x, s.y, s.z, s.maxDist, 0);
        }
        return fin;
    }

    private static float verifyScene(String sceneName, List<BlockEdit> blocks, float lx, float ly, float lz, List<Src> sources) {
        try (AcousticEngine rust = new NativeAcousticEngine();
             AcousticEngine java = new JavaAcousticEngine()) {
            applyBlocks(rust, java, blocks);
            ByteBuffer outRust = AcousticProtocol.allocateDirectLE(AcousticProtocol.frameOutBytes(Math.max(1, sources.size())));
            ByteBuffer outJava = AcousticProtocol.allocateDirectLE(AcousticProtocol.frameOutBytes(Math.max(1, sources.size())));

            float maxDiff = 0.0f;
            String worstField = "none";

            // Run 5 consecutive ticks to verify both cold-start, EMA smoothing, slerp, and spatial cache hits!
            for (int tick = 1; tick <= 5; tick++) {
                float curLx = lx + (tick == 4 ? 0.8f : 0.0f); // move >0.5m on tick 4 to test cache invalidation & EMA move boost
                ByteBuffer fin = buildFrameIn(tick, curLx, ly, lz, sources, 0);
                rust.tickFrame(fin, outRust);
                java.tickFrame(fin, outJava);

                int stR = outRust.getInt(AcousticProtocol.OUT_STATUS_CODE);
                int stJ = outJava.getInt(AcousticProtocol.OUT_STATUS_CODE);
                if (stR != 0 || stJ != 0) {
                    throw new AssertionError(sceneName + " status mismatch: rust=" + stR + " java=" + stJ);
                }
                int loadedR = outRust.getInt(AcousticProtocol.OUT_LOADED_SECTIONS);
                int loadedJ = outJava.getInt(AcousticProtocol.OUT_LOADED_SECTIONS);
                if (loadedR != loadedJ) {
                    throw new AssertionError(sceneName + " loaded_sections mismatch: rust=" + loadedR + " java=" + loadedJ);
                }
                int hitsR = outRust.getInt(AcousticProtocol.OUT_CACHE_HITS);
                int hitsJ = outJava.getInt(AcousticProtocol.OUT_CACHE_HITS);
                if (hitsR != hitsJ) {
                    throw new AssertionError(sceneName + " tick " + tick + " cache_hits mismatch: rust=" + hitsR + " java=" + hitsJ);
                }

                // Compare all 24 header floats (offsets 32..124)
                for (int off = 32; off < 128; off += 4) {
                    float vr = outRust.getFloat(off);
                    float vj = outJava.getFloat(off);
                    float diff = Math.abs(vr - vj);
                    if (diff > maxDiff) {
                        maxDiff = diff;
                        worstField = "hdr@" + off + " (tick=" + tick + ", rust=" + vr + ", java=" + vj + ")";
                    }
                }

                // Compare all per-source outputs
                for (int i = 0; i < sources.size(); i++) {
                    int base = AcousticProtocol.FRAME_OUT_HEADER_BYTES + i * AcousticProtocol.SOURCE_OUT_STRIDE;
                    if (outRust.getLong(base) != outJava.getLong(base)) {
                        throw new AssertionError(sceneName + " source_id mismatch at " + i);
                    }
                    for (int f = 8; f < 68; f += 4) {
                        float vr = outRust.getFloat(base + f);
                        float vj = outJava.getFloat(base + f);
                        float diff = Math.abs(vr - vj);
                        if (diff > maxDiff) {
                            maxDiff = diff;
                            worstField = "src[" + i + "]@" + f + " (tick=" + tick + ", rust=" + vr + ", java=" + vj + ")";
                        }
                    }
                    if (outRust.getInt(base + 68) != outJava.getInt(base + 68)) {
                        throw new AssertionError(sceneName + " flags_out mismatch at src[" + i + "]");
                    }
                }
            }

            System.out.printf(Locale.ROOT, "  [%-28s] maxAbsDiff = %.2e  (worst: %s)%n", sceneName, maxDiff, worstField);
            if (maxDiff > TOLERANCE) {
                throw new AssertionError(sceneName + " parity exceeded " + TOLERANCE + ": " + maxDiff + " at " + worstField);
            }
            return maxDiff;
        }
    }

    private static void verifyZeroAllocations() {
        List<BlockEdit> blocks = new ArrayList<>();
        for (int x = -10; x <= 10; x++) {
            for (int z = -10; z <= 10; z++) {
                blocks.add(new BlockEdit(x, 0, z, STONE));
            }
        }
        for (int y = 1; y <= 4; y++) {
            for (int z = -4; z <= 4; z++) {
                blocks.add(new BlockEdit(4, y, z, STONE));
            }
        }
        List<Src> srcs = new ArrayList<>();
        for (int i = 0; i < 64; i++) {
            srcs.add(new Src(i + 1L, 8.2f + (i % 4) * 0.5f, 1.5f + ((i / 16) % 2) * 0.4f, -1.5f + ((i / 4) % 4) * 0.6f, 64.0f));
        }

        try (AcousticEngine rust = new NativeAcousticEngine();
             AcousticEngine java = new JavaAcousticEngine()) {
            applyBlocks(rust, java, blocks);
            ByteBuffer fin = buildFrameIn(1, 0.5f, 2.5f, 0.5f, srcs, 0);
            ByteBuffer outR = AcousticProtocol.allocateDirectLE(AcousticProtocol.frameOutBytes(srcs.size()));
            ByteBuffer outJ = AcousticProtocol.allocateDirectLE(AcousticProtocol.frameOutBytes(srcs.size()));

            for (int i = 0; i < 200; i++) {
                fin.putLong(AcousticProtocol.IN_TICK_INDEX, i + 1L);
                rust.tickFrame(fin, outR);
                java.tickFrame(fin, outJ);
            }

            ThreadMXBean mx = (ThreadMXBean) ManagementFactory.getThreadMXBean();
            long tid = Thread.currentThread().threadId();

            long j0 = mx.getThreadAllocatedBytes(tid);
            for (int i = 0; i < 500; i++) {
                fin.putLong(AcousticProtocol.IN_TICK_INDEX, 1000L + i);
                java.tickFrame(fin, outJ);
            }
            long jAlloc = mx.getThreadAllocatedBytes(tid) - j0;

            long r0 = mx.getThreadAllocatedBytes(tid);
            for (int i = 0; i < 500; i++) {
                fin.putLong(AcousticProtocol.IN_TICK_INDEX, 2000L + i);
                rust.tickFrame(fin, outR);
            }
            long rAlloc = mx.getThreadAllocatedBytes(tid) - r0;

            System.out.printf("  [Zero-Allocation 500 ticks   ] JavaFallback=%d bytes, Rust+JNI=%d bytes%n", jAlloc, rAlloc);
            if (jAlloc != 0 || rAlloc != 0) {
                throw new AssertionError("Hot-loop allocation detected! java=" + jAlloc + " rust=" + rAlloc);
            }
        }
    }

    public static void main(String[] args) {
        System.out.println("=== Golden Parity (Rust AVX2 vs Java Fallback, tol=1e-4) & Zero-Alloc Suite ===");

        // 1. Open Field
        List<BlockEdit> s1 = new ArrayList<>();
        for (int x = -32; x <= 32; x++) for (int z = -32; z <= 32; z++) s1.add(new BlockEdit(x, 0, z, STONE));
        verifyScene("1. Open Field", s1, 0.5f, 2.62f, 0.5f, List.of(
                new Src(1, 15f, 2f, 0f, 64f), new Src(2, -28f, 3f, 20f, 64f), new Src(3, 5f, 12f, -40f, 64f)));

        // 2. Stone Box 10x10x10
        List<BlockEdit> s2 = new ArrayList<>();
        for (int x = 0; x <= 10; x++) for (int y = 0; y <= 10; y++) for (int z = 0; z <= 10; z++) {
            if (x == 0 || x == 10 || y == 0 || y == 10 || z == 0 || z == 10) s2.add(new BlockEdit(x, y, z, STONE));
        }
        verifyScene("2. Stone Box 10x10x10", s2, 5.0f, 3.0f, 5.0f, List.of(
                new Src(10, 8.5f, 2.5f, 5.0f, 64f), new Src(11, 14.0f, 3.0f, 5.0f, 64f)));

        // 3. 90-Degree Corridor
        List<BlockEdit> s3 = new ArrayList<>();
        for (int x = -2; x <= 12; x++) for (int y = 0; y <= 5; y++) for (int z = -2; z <= 12; z++) {
            boolean leg1 = x >= 0 && x <= 10 && y >= 1 && y <= 4 && z >= 0 && z <= 2;
            boolean leg2 = x >= 8 && x <= 10 && y >= 1 && y <= 4 && z >= 0 && z <= 10;
            if (!leg1 && !leg2) s3.add(new BlockEdit(x, y, z, STONE));
        }
        verifyScene("3. 90-Degree Corridor", s3, 1.5f, 2.5f, 1.5f, List.of(
                new Src(20, 9.5f, 2.5f, 9.5f, 64f)));

        // 4. Half-Slab Wall (bottom & top slabs + wool)
        List<BlockEdit> s4 = new ArrayList<>();
        for (int z = -4; z <= 4; z++) {
            s4.add(new BlockEdit(4, 1, z, BOT_SLAB));
            s4.add(new BlockEdit(4, 2, z, TOP_SLAB));
            s4.add(new BlockEdit(5, 1, z, WOOL));
        }
        verifyScene("4. Half-Slab Wall", s4, 0.5f, 1.75f, 0.5f, List.of(
                new Src(30, 8.5f, 1.25f, 0.5f, 64f),
                new Src(31, 8.5f, 1.75f, 0.5f, 64f),
                new Src(32, 8.5f, 2.75f, 0.5f, 64f)));

        // 5. Wall with Doorway Opening + Thin Door Pane
        List<BlockEdit> s5 = new ArrayList<>();
        for (int y = 0; y <= 5; y++) for (int z = -6; z <= 6; z++) {
            if (z == 0 && (y == 1 || y == 2)) {
                s5.add(new BlockEdit(5, y, z, DOOR_PANE));
            } else if (!(z == 2 && (y == 1 || y == 2))) {
                s5.add(new BlockEdit(5, y, z, STONE));
            }
        }
        verifyScene("5. Wall with Doorway", s5, 0.5f, 2.0f, 0.5f, List.of(
                new Src(40, 10.5f, 2.0f, -2.0f, 64f),
                new Src(41, 10.5f, 2.0f, 0.5f, 64f)));

        // 6. 64-Source Mob Farm in 4x4 Pen
        List<BlockEdit> s6 = new ArrayList<>();
        for (int x = -20; x <= 20; x++) for (int z = -20; z <= 20; z++) s6.add(new BlockEdit(x, 0, z, STONE));
        for (int x = 10; x <= 14; x++) { s6.add(new BlockEdit(x, 1, -2, WOOD)); s6.add(new BlockEdit(x, 1, 2, WOOD)); }
        for (int z = -2; z <= 2; z++) { s6.add(new BlockEdit(10, 1, z, WOOD)); s6.add(new BlockEdit(14, 1, z, WOOD)); }
        List<Src> farm = new ArrayList<>(64);
        for (int i = 0; i < 64; i++) {
            farm.add(new Src(100L + i, 10.5f + (i % 8) * 0.38f, 1.2f + ((i / 32) % 2) * 0.4f, -1.5f + ((i / 8) % 4) * 0.75f, 64f));
        }
        verifyScene("6. 64-Mob Farm 4x4 Pen", s6, 0.5f, 2.62f, 0.5f, farm);

        verifyOverworld24Sections();
        verifyZeroAllocations();
        System.out.println("ALL GOLDEN PARITY & ZERO-ALLOCATION TESTS PASSED!");
    }

    private static void verifyOverworld24Sections() {
        try (AcousticEngine rust = new NativeAcousticEngine();
             AcousticEngine java = new JavaAcousticEngine()) {
            // Upload all 24 Overworld vertical sections (sy = -4..+19) in ascending order via batch API,
            // placing stone rooms + divider walls in sy = -2 (deepslate cave) and sy = 0 (surface) followed
            // by empty sky sections sy = 12..19. Guards against vertical toroidal wraparound eviction.
            ByteBuffer batch = AcousticProtocol.allocateDirectLE(24 * AcousticProtocol.SECTION_BATCH_STRIDE);
            short[] room = new short[AcousticVoxel.SECTION_VOXEL_COUNT];
            long roomMask = 0L;
            for (int y = 2; y <= 10; y++) {
                for (int z = 2; z <= 13; z++) {
                    for (int x = 2; x <= 13; x++) {
                        boolean shell = x == 2 || x == 13 || y == 2 || y == 10 || z == 2 || z == 13;
                        boolean divider = (x == 7 || x == 8) && y > 2 && y < 10 && z > 2 && z < 13;
                        if (shell || divider) {
                            int idx = AcousticVoxel.voxelIndex(x, y, z);
                            room[idx] = STONE;
                            roomMask |= 1L << AcousticVoxel.macroBitIndex(x, y, z);
                        }
                    }
                }
            }

            for (int i = 0; i < 24; i++) {
                int sy = -4 + i;
                int base = i * AcousticProtocol.SECTION_BATCH_STRIDE;
                batch.putInt(base, 0);
                batch.putInt(base + 4, sy);
                batch.putInt(base + 8, 0);
                boolean hasRoom = (sy == -2 || sy == 0);
                batch.putInt(base + 12, hasRoom ? 1 : 0);
                batch.putLong(base + 16, hasRoom ? roomMask : 0L);
                if (hasRoom) {
                    int vBase = base + AcousticProtocol.SECTION_BATCH_HEADER_BYTES;
                    for (int k = 0; k < AcousticVoxel.SECTION_VOXEL_COUNT; k++) {
                        batch.putShort(vBase + (k << 1), room[k]);
                    }
                }
            }

            rust.uploadSectionsBatch(24, batch);
            java.uploadSectionsBatch(24, batch);

            List<Src> srcs = List.of(
                    new Src(501L, 10.5f, -26.5f, 7.5f, 64f), // occluded behind 2-block wall at sy=-2
                    new Src(502L, 5.5f, -26.5f, 9.5f, 64f)   // same chamber at sy=-2 (reverb)
            );
            ByteBuffer fin = buildFrameIn(1, 4.5f, -26.5f, 7.5f, srcs, 0);
            ByteBuffer outR = AcousticProtocol.allocateDirectLE(AcousticProtocol.frameOutBytes(srcs.size()));
            ByteBuffer outJ = AcousticProtocol.allocateDirectLE(AcousticProtocol.frameOutBytes(srcs.size()));
            rust.tickFrame(fin, outR);
            java.tickFrame(fin, outJ);

            int b0 = AcousticProtocol.FRAME_OUT_HEADER_BYTES;
            int b1 = b0 + AcousticProtocol.SOURCE_OUT_STRIDE;
            float occ = outR.getFloat(b0 + AcousticProtocol.SRC_OUT_OCCLUSION);
            float rev = outR.getFloat(b1 + AcousticProtocol.SRC_OUT_SEND_GAIN_0)
                    + outR.getFloat(b1 + AcousticProtocol.SRC_OUT_SEND_GAIN_1)
                    + outR.getFloat(b1 + AcousticProtocol.SRC_OUT_SEND_GAIN_2)
                    + outR.getFloat(b1 + AcousticProtocol.SRC_OUT_SEND_GAIN_3);
            if (occ < 0.75f || rev < 0.4f) {
                throw new AssertionError("Overworld 24-section vertical eviction regression! occ=" + occ + " revSum=" + rev);
            }
            float maxDiff = 0.0f;
            for (int i = 0; i < srcs.size(); i++) {
                int base = AcousticProtocol.FRAME_OUT_HEADER_BYTES + i * AcousticProtocol.SOURCE_OUT_STRIDE;
                for (int f = 8; f < 68; f += 4) {
                    maxDiff = Math.max(maxDiff, Math.abs(outR.getFloat(base + f) - outJ.getFloat(base + f)));
                }
            }
            System.out.printf(Locale.ROOT, "  [%-28s] maxAbsDiff = %.2e  (occ=%.2f, revSum=%.2f)%n",
                    "7. Overworld 24-Sec Cave", maxDiff, occ, rev);
            if (maxDiff > TOLERANCE) {
                throw new AssertionError("Overworld 24-section parity exceeded " + TOLERANCE + ": " + maxDiff);
            }
        }
    }
}
