package com.redsmods.sound_physics_perfected.acoustic.core;

import java.nio.ByteBuffer;

/**
 * Single 16x16x16 acoustic section with 4x4x4 hierarchical occupancy bitmask.
 * When macroMask == 0, voxels may be null (all air) and DDA skips all 16 blocks in 1 step.
 */
public final class AcousticSection {
    public int sx;
    public int sy;
    public int sz;
    public boolean occupied;
    public long macroMask;
    public int version;
    public short[] voxels; // length 4096 when non-empty, null when empty

    public void reset() {
        occupied = false;
        macroMask = 0L;
        voxels = null;
        version++;
    }

    public void loadFromBuffer(int sx, int sy, int sz, long macroMask, ByteBuffer voxelsBuf) {
        this.sx = sx;
        this.sy = sy;
        this.sz = sz;
        this.occupied = true;
        this.macroMask = macroMask;
        this.version++;
        if (macroMask == 0L || voxelsBuf == null) {
            this.macroMask = 0L;
            this.voxels = null;
            return;
        }
        if (this.voxels == null) {
            this.voxels = new short[AcousticVoxel.SECTION_VOXEL_COUNT];
        }
        for (int i = 0; i < AcousticVoxel.SECTION_VOXEL_COUNT; i++) {
            this.voxels[i] = voxelsBuf.getShort(i << 1);
        }
    }

    public void loadFromBatchBuffer(int sx, int sy, int sz, long macroMask, ByteBuffer batchBuf, int voxelOffset) {
        this.sx = sx;
        this.sy = sy;
        this.sz = sz;
        this.occupied = true;
        this.macroMask = macroMask;
        this.version++;
        if (macroMask == 0L) {
            this.voxels = null;
            return;
        }
        if (this.voxels == null) {
            this.voxels = new short[AcousticVoxel.SECTION_VOXEL_COUNT];
        }
        for (int i = 0; i < AcousticVoxel.SECTION_VOXEL_COUNT; i++) {
            this.voxels[i] = batchBuf.getShort(voxelOffset + (i << 1));
        }
    }

    public void setVoxel(int lx, int ly, int lz, short packed) {
        boolean nonAir = AcousticVoxel.isNonAir(packed);
        int bit = AcousticVoxel.macroBitIndex(lx, ly, lz);
        if (!nonAir) {
            if (voxels == null) return;
            int idx = AcousticVoxel.voxelIndex(lx, ly, lz);
            if (voxels[idx] == packed) return;
            voxels[idx] = packed;
            recomputeMacroCellBit(lx & 12, ly & 12, lz & 12, bit);
            if (macroMask == 0L) {
                voxels = null;
            }
            version++;
            return;
        }
        if (voxels == null) {
            voxels = new short[AcousticVoxel.SECTION_VOXEL_COUNT];
        }
        int idx = AcousticVoxel.voxelIndex(lx, ly, lz);
        if (voxels[idx] == packed) return;
        voxels[idx] = packed;
        macroMask |= (1L << bit);
        version++;
    }

    private void recomputeMacroCellBit(int bx, int by, int bz, int bit) {
        short[] v = this.voxels;
        for (int dy = 0; dy < 4; dy++) {
            int yBase = (by + dy) << 8;
            for (int dz = 0; dz < 4; dz++) {
                int yzBase = yBase | ((bz + dz) << 4);
                for (int dx = 0; dx < 4; dx++) {
                    if (AcousticVoxel.isNonAir(v[yzBase | (bx + dx)])) {
                        macroMask |= (1L << bit);
                        return;
                    }
                }
            }
        }
        macroMask &= ~(1L << bit);
    }

    public short getVoxelUnchecked(int lx, int ly, int lz) {
        short[] v = this.voxels;
        if (v == null) return AcousticVoxel.AIR;
        return v[((ly & 15) << 8) | ((lz & 15) << 4) | (lx & 15)];
    }
}
