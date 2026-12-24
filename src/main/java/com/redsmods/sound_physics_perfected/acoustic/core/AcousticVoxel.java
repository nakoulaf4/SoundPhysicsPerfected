package com.redsmods.sound_physics_perfected.acoustic.core;

import java.nio.ByteBuffer;

/**
 * Compact 16-bit acoustic voxel encoding shared identically between Rust (u16) and Java (short).
 *
 * Bit layout:
 *   Bits  0..3  (4 bits): absorption_idx   (0..15) - LUT index for broadband/HF absorption & occlusion
 *   Bits  4..7  (4 bits): reflectivity_idx (0..15) - LUT index for broadband/HF energy reflection
 *   Bits  8..11 (4 bits): shape_class      (0..15) - analytic intersection geometry class
 *   Bit  12     (1 bit) : is_solid_occluder        - participates in direct occlusion/permeation
 *   Bit  13     (1 bit) : is_reflective            - reflects reverb rays
 *   Bits 14..15 (2 bits): custom_flags             - reserved material / config flags
 */
public final class AcousticVoxel {
    private AcousticVoxel() {}

    public static final int SECTION_SIZE = 16;
    public static final int SECTION_VOXEL_COUNT = 4096;

    public static final int ABSORPTION_MASK = 0x000F;
    public static final int REFLECTIVITY_SHIFT = 4;
    public static final int REFLECTIVITY_MASK = 0x00F0;
    public static final int SHAPE_SHIFT = 8;
    public static final int SHAPE_MASK = 0x0F00;
    public static final int FLAG_SOLID_OCCLUDER = 1 << 12;
    public static final int FLAG_REFLECTIVE = 1 << 13;
    public static final int CUSTOM_FLAGS_SHIFT = 14;
    public static final int CUSTOM_FLAGS_MASK = 0xC000;

    // Shape classes (bits 8..11)
    public static final int SHAPE_AIR = 0;
    public static final int SHAPE_FULL_CUBE = 1;
    public static final int SHAPE_BOTTOM_SLAB = 2;
    public static final int SHAPE_TOP_SLAB = 3;
    public static final int SHAPE_THIN_PANE = 4;
    public static final int SHAPE_PARTIAL = 5;
    public static final int SHAPE_FLUID = 6;

    // Material LUT indices (0..15)
    public static final int MAT_AIR = 0;
    public static final int MAT_FOLIAGE = 1;
    public static final int MAT_GLASS = 2;
    public static final int MAT_CLOTH_SNOW = 3;
    public static final int MAT_WOOL = 4;
    public static final int MAT_WOOD = 5;
    public static final int MAT_DIRT = 6;
    public static final int MAT_CLAY = 7;
    public static final int MAT_STONE = 8;
    public static final int MAT_HARD_STONE = 9;
    public static final int MAT_METAL = 10;
    public static final int MAT_OBSIDIAN = 11;
    public static final int MAT_WATER = 12;
    public static final int MAT_LAVA = 13;
    public static final int MAT_SOFT_ORGANIC = 14;
    public static final int MAT_MAX_ABSORB = 15;

    // Custom flags (bits 14..15)
    public static final int CUSTOM_NONE = 0;
    public static final int CUSTOM_VIBRATION_DAMPENER = 1;
    public static final int CUSTOM_CONFIG_OVERRIDE = 2;
    public static final int CUSTOM_BARRIER = 3;

    public static final short AIR = 0;

    public static final int MATERIAL_COUNT = 16;

    // Default LUT tables (16 entries each)
    public static final float[] DEFAULT_ABSORPTION_BROADBAND = {
            0.00f, // 0: Air
            0.22f, // 1: Foliage / Leaves
            0.45f, // 2: Glass / Ice
            0.85f, // 3: Cloth / Carpet / Snow
            2.40f, // 4: Wool / Vibration dampener
            0.75f, // 5: Wood
            0.95f, // 6: Dirt / Sand / Gravel
            1.10f, // 7: Clay / Terracotta
            1.35f, // 8: Stone / Brick / Deepslate
            1.55f, // 9: Hard Stone / Basalt
            1.85f, // 10: Metal
            2.80f, // 11: Obsidian / Bedrock
            0.18f, // 12: Water
            0.35f, // 13: Lava
            1.30f, // 14: Soft Organic (hay/moss/sponge)
            3.50f  // 15: Custom max absorb
    };

    public static final float[] DEFAULT_ABSORPTION_HF = {
            0.00f, // 0: Air
            0.45f, // 1: Foliage
            0.75f, // 2: Glass
            1.65f, // 3: Cloth / Snow
            4.20f, // 4: Wool
            1.35f, // 5: Wood
            1.60f, // 6: Dirt
            1.80f, // 7: Clay
            2.30f, // 8: Stone
            2.60f, // 9: Hard Stone
            3.10f, // 10: Metal
            4.60f, // 11: Obsidian
            0.55f, // 12: Water
            0.85f, // 13: Lava
            2.40f, // 14: Soft Organic
            5.50f  // 15: Custom max absorb
    };

    public static final float[] DEFAULT_REFLECTIVITY_BROADBAND = {
            0.00f, // 0: Air
            0.20f, // 1: Foliage
            0.82f, // 2: Glass
            0.18f, // 3: Cloth / Snow
            0.10f, // 4: Wool
            0.65f, // 5: Wood
            0.40f, // 6: Dirt
            0.72f, // 7: Clay
            0.88f, // 8: Stone
            0.90f, // 9: Hard Stone
            0.95f, // 10: Metal
            0.92f, // 11: Obsidian
            0.35f, // 12: Water
            0.30f, // 13: Lava
            0.22f, // 14: Soft Organic
            0.05f  // 15: Custom max absorb
    };

    public static final float[] DEFAULT_REFLECTIVITY_HF = {
            0.00f, // 0: Air
            0.15f, // 1: Foliage
            0.88f, // 2: Glass
            0.10f, // 3: Cloth / Snow
            0.05f, // 4: Wool
            0.55f, // 5: Wood
            0.30f, // 6: Dirt
            0.65f, // 7: Clay
            0.82f, // 8: Stone
            0.86f, // 9: Hard Stone
            0.94f, // 10: Metal
            0.88f, // 11: Obsidian
            0.25f, // 12: Water
            0.20f, // 13: Lava
            0.12f, // 14: Soft Organic
            0.03f  // 15: Custom max absorb
    };

    public static short pack(int absorptionIdx, int reflectivityIdx, int shapeClass,
                             boolean solidOccluder, boolean reflective, int customFlags) {
        int val = (absorptionIdx & 0xF)
                | ((reflectivityIdx & 0xF) << REFLECTIVITY_SHIFT)
                | ((shapeClass & 0xF) << SHAPE_SHIFT)
                | (solidOccluder ? FLAG_SOLID_OCCLUDER : 0)
                | (reflective ? FLAG_REFLECTIVE : 0)
                | ((customFlags & 0x3) << CUSTOM_FLAGS_SHIFT);
        return (short) val;
    }

    public static int absorptionIdx(short packed) {
        return packed & ABSORPTION_MASK;
    }

    public static int reflectivityIdx(short packed) {
        return (packed & REFLECTIVITY_MASK) >>> REFLECTIVITY_SHIFT;
    }

    public static int shapeClass(short packed) {
        return (packed & SHAPE_MASK) >>> SHAPE_SHIFT;
    }

    public static boolean isSolidOccluder(short packed) {
        return (packed & FLAG_SOLID_OCCLUDER) != 0;
    }

    public static boolean isReflective(short packed) {
        return (packed & FLAG_REFLECTIVE) != 0;
    }

    public static int customFlags(short packed) {
        return (packed & CUSTOM_FLAGS_MASK) >>> CUSTOM_FLAGS_SHIFT;
    }

    public static boolean isNonAir(short packed) {
        return shapeClass(packed) != SHAPE_AIR || (packed & (FLAG_SOLID_OCCLUDER | FLAG_REFLECTIVE)) != 0;
    }

    /** Voxel array index: (y << 8) | (z << 4) | x for local coordinates in [0..15]. */
    public static int voxelIndex(int lx, int ly, int lz) {
        return ((ly & 15) << 8) | ((lz & 15) << 4) | (lx & 15);
    }

    /** Macro 4x4x4 bit index [0..63]: ((y >> 2) << 4) | ((z >> 2) << 2) | (x >> 2). */
    public static int macroBitIndex(int lx, int ly, int lz) {
        return (((ly & 15) >> 2) << 4) | (((lz & 15) >> 2) << 2) | ((lx & 15) >> 2);
    }

    public static long computeMacroMask(short[] voxels) {
        long mask = 0L;
        for (int y = 0; y < 16; y++) {
            int yBase = y << 8;
            int my = (y >> 2) << 4;
            for (int z = 0; z < 16; z++) {
                int yzBase = yBase | (z << 4);
                int myz = my | ((z >> 2) << 2);
                for (int x = 0; x < 16; x++) {
                    if (isNonAir(voxels[yzBase | x])) {
                        mask |= 1L << (myz | (x >> 2));
                    }
                }
            }
        }
        return mask;
    }

    public static void fillDefaultMaterialLut(ByteBuffer dst) {
        for (int i = 0; i < MATERIAL_COUNT; i++) {
            dst.putFloat(i * 4, DEFAULT_ABSORPTION_BROADBAND[i]);
            dst.putFloat(64 + i * 4, DEFAULT_ABSORPTION_HF[i]);
            dst.putFloat(128 + i * 4, DEFAULT_REFLECTIVITY_BROADBAND[i]);
            dst.putFloat(192 + i * 4, DEFAULT_REFLECTIVITY_HF[i]);
        }
    }
}
