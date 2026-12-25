package com.redsmods.sound_physics_perfected.acoustic.core;

import java.nio.ByteBuffer;

/**
 * 16x32x16 (8192 slots, 256x512x256 blocks) sliding toroidal 3D section grid.
 * Covers all 24 Overworld vertical sections (sy = -4..+19, y = -64..+319) with zero vertical wraparound.
 * O(1) bitmask slot indexing with coordinate tag verification and zero hot-loop allocations.
 */
public final class ToroidalSectionGrid {
    public static final int GRID_DIM_XZ = 16;
    public static final int GRID_MASK_XZ = GRID_DIM_XZ - 1;
    public static final int GRID_DIM_Y = 32;
    public static final int GRID_MASK_Y = GRID_DIM_Y - 1;
    public static final int TOTAL_SLOTS = GRID_DIM_XZ * GRID_DIM_Y * GRID_DIM_XZ; // 8192

    private final AcousticSection[] slots = new AcousticSection[TOTAL_SLOTS];
    private int loadedSections = 0;
    private long worldEpoch = 1L;

    public ToroidalSectionGrid() {
        for (int i = 0; i < TOTAL_SLOTS; i++) {
            slots[i] = new AcousticSection();
        }
    }

    public static int slotIndex(int sx, int sy, int sz) {
        return ((sy & GRID_MASK_Y) << 8) | ((sz & GRID_MASK_XZ) << 4) | (sx & GRID_MASK_XZ);
    }

    public AcousticSection getSection(int sx, int sy, int sz) {
        AcousticSection sec = slots[slotIndex(sx, sy, sz)];
        if (sec.occupied && sec.sx == sx && sec.sy == sy && sec.sz == sz) {
            return sec;
        }
        return null;
    }

    public void uploadSection(int sx, int sy, int sz, long macroMask, ByteBuffer voxels4096) {
        AcousticSection sec = slots[slotIndex(sx, sy, sz)];
        boolean wasOccupied = sec.occupied;
        sec.loadFromBuffer(sx, sy, sz, macroMask, voxels4096);
        if (!wasOccupied) {
            loadedSections++;
        }
        worldEpoch++;
    }

    public void uploadSectionsBatch(int count, ByteBuffer batchBuf) {
        for (int i = 0; i < count; i++) {
            int base = i * AcousticProtocol.SECTION_BATCH_STRIDE;
            int sx = batchBuf.getInt(base);
            int sy = batchBuf.getInt(base + 4);
            int sz = batchBuf.getInt(base + 8);
            int flags = batchBuf.getInt(base + 12);
            long macroMask = batchBuf.getLong(base + 16);
            AcousticSection sec = slots[slotIndex(sx, sy, sz)];
            boolean wasOccupied = sec.occupied;
            if ((flags & 1) == 0 || macroMask == 0L) {
                sec.loadFromBatchBuffer(sx, sy, sz, 0L, batchBuf, base + AcousticProtocol.SECTION_BATCH_HEADER_BYTES);
            } else {
                sec.loadFromBatchBuffer(sx, sy, sz, macroMask, batchBuf, base + AcousticProtocol.SECTION_BATCH_HEADER_BYTES);
            }
            if (!wasOccupied) {
                loadedSections++;
            }
        }
        if (count > 0) {
            worldEpoch++;
        }
    }

    public void unloadSection(int sx, int sy, int sz) {
        AcousticSection sec = slots[slotIndex(sx, sy, sz)];
        if (sec.occupied && sec.sx == sx && sec.sy == sy && sec.sz == sz) {
            sec.reset();
            loadedSections--;
            worldEpoch++;
        }
    }

    public void updateBlocksBatch(int count, ByteBuffer deltasBuf) {
        boolean changed = false;
        for (int i = 0; i < count; i++) {
            int off = i * AcousticProtocol.BLOCK_DELTA_STRIDE;
            int x = deltasBuf.getInt(off);
            int y = deltasBuf.getInt(off + 4);
            int z = deltasBuf.getInt(off + 8);
            short packed = deltasBuf.getShort(off + 12);

            int sx = x >> 4;
            int sy = y >> 4;
            int sz = z >> 4;
            AcousticSection sec = getSection(sx, sy, sz);
            if (sec == null) {
                if (!AcousticVoxel.isNonAir(packed)) {
                    continue;
                }
                // Materialize section slot if a non-air block lands inside an unloaded slot
                sec = slots[slotIndex(sx, sy, sz)];
                boolean wasOccupied = sec.occupied;
                sec.sx = sx;
                sec.sy = sy;
                sec.sz = sz;
                sec.occupied = true;
                sec.macroMask = 0L;
                sec.voxels = null;
                if (!wasOccupied) {
                    loadedSections++;
                }
            }
            sec.setVoxel(x & 15, y & 15, z & 15, packed);
            changed = true;
        }
        if (changed) {
            worldEpoch++;
        }
    }

    public void clear() {
        for (int i = 0; i < TOTAL_SLOTS; i++) {
            slots[i].reset();
        }
        loadedSections = 0;
        worldEpoch++;
    }

    public int getLoadedSections() {
        return loadedSections;
    }

    public long getWorldEpoch() {
        return worldEpoch;
    }

    public short getVoxel(int x, int y, int z) {
        AcousticSection sec = getSection(x >> 4, y >> 4, z >> 4);
        if (sec == null) {
            return AcousticVoxel.AIR;
        }
        return sec.getVoxelUnchecked(x & 15, y & 15, z & 15);
    }
}
