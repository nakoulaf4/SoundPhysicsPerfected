package com.redsmods.sound_physics_perfected.acoustic.mc;

import com.redsmods.sound_physics_perfected.acoustic.core.AcousticVoxel;
import net.minecraft.util.BitStorage;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.util.Arrays;

/**
 * Zero-allocation baker converting a Minecraft LevelChunkSection into a packed short[4096] + 64-bit macroMask.
 * Uses PalettedContainer's internal palette + BitStorage.unpack() when accessible (translating each palette entry once),
 * and cleanly falls back to PalettedContainer.get(x, y, z) otherwise.
 */
public final class SectionBaker {
    private static final int MAX_FAST_PALETTE = 512;
    private static final long[] MACRO_BIT_FOR_INDEX = new long[AcousticVoxel.SECTION_VOXEL_COUNT];

    private static final MethodHandle DATA_GETTER;
    private static final MethodHandle STORAGE_GETTER;
    private static final MethodHandle PALETTE_GETTER;

    static {
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int idx = AcousticVoxel.voxelIndex(x, y, z);
                    MACRO_BIT_FOR_INDEX[idx] = 1L << AcousticVoxel.macroBitIndex(x, y, z);
                }
            }
        }

        MethodHandle dataH = null;
        MethodHandle storageH = null;
        MethodHandle paletteH = null;
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            Field dataField = null;
            for (Field f : PalettedContainer.class.getDeclaredFields()) {
                if (Record.class.isAssignableFrom(f.getType())) {
                    dataField = f;
                    break;
                }
            }
            if (dataField != null) {
                dataField.setAccessible(true);
                Class<?> dataCls = dataField.getType();
                Field storageField = null;
                Field paletteField = null;
                for (Field df : dataCls.getDeclaredFields()) {
                    if (BitStorage.class.isAssignableFrom(df.getType())) {
                        storageField = df;
                    } else if (Palette.class.isAssignableFrom(df.getType())) {
                        paletteField = df;
                    }
                }
                if (storageField != null && paletteField != null) {
                    storageField.setAccessible(true);
                    paletteField.setAccessible(true);
                    dataH = lookup.unreflectGetter(dataField);
                    storageH = lookup.unreflectGetter(storageField);
                    paletteH = lookup.unreflectGetter(paletteField);
                }
            }
        } catch (Throwable ignored) {
            dataH = null;
            storageH = null;
            paletteH = null;
        }
        DATA_GETTER = dataH;
        STORAGE_GETTER = storageH;
        PALETTE_GETTER = paletteH;
    }

    // Reusable per-baker scratch arrays (client thread only -> zero allocations per bake)
    private final int[] scratchIds = new int[AcousticVoxel.SECTION_VOXEL_COUNT];
    private final short[] paletteLut = new short[MAX_FAST_PALETTE];

    /**
     * Bakes a LevelChunkSection into {@code outVoxels} (length 4096) and returns the 64-bit 4x4x4 macroMask.
     * If return value is 0L, the section is completely air and {@code outVoxels} contents need not be uploaded.
     */
    @SuppressWarnings("unchecked")
    public long bake(LevelChunkSection section, short[] outVoxels) {
        if (section == null || section.hasOnlyAir()) {
            return 0L;
        }
        PalettedContainer<BlockState> states = section.getStates();
        if (DATA_GETTER != null && STORAGE_GETTER != null && PALETTE_GETTER != null) {
            try {
                Object data = DATA_GETTER.invoke(states);
                if (data != null) {
                    BitStorage storage = (BitStorage) STORAGE_GETTER.invoke(data);
                    Palette<BlockState> palette = (Palette<BlockState>) PALETTE_GETTER.invoke(data);
                    return bakeViaPalette(storage, palette, outVoxels);
                }
            } catch (Throwable ignored) {
                // Fall back to public getter path below
            }
        }
        return bakeFallback(states, outVoxels);
    }

    private long bakeViaPalette(BitStorage storage, Palette<BlockState> palette, short[] outVoxels) {
        int paletteSize = palette.getSize();
        if (paletteSize <= 0) {
            return 0L;
        }
        if (paletteSize == 1) {
            short packed = AcousticMaterialClassifier.classify(palette.valueFor(0));
            if (!AcousticVoxel.isNonAir(packed)) {
                return 0L;
            }
            Arrays.fill(outVoxels, packed);
            return -1L;
        }

        if (paletteSize <= MAX_FAST_PALETTE) {
            boolean anyNonAir = false;
            for (int p = 0; p < paletteSize; p++) {
                short packed = AcousticMaterialClassifier.classify(palette.valueFor(p));
                paletteLut[p] = packed;
                if (AcousticVoxel.isNonAir(packed)) {
                    anyNonAir = true;
                }
            }
            if (!anyNonAir) {
                return 0L;
            }
            storage.unpack(scratchIds);
            long macroMask = 0L;
            for (int i = 0; i < AcousticVoxel.SECTION_VOXEL_COUNT; i++) {
                int pid = scratchIds[i];
                short packed = (pid >= 0 && pid < paletteSize) ? paletteLut[pid] : AcousticVoxel.AIR;
                outVoxels[i] = packed;
                if (AcousticVoxel.isNonAir(packed)) {
                    macroMask |= MACRO_BIT_FOR_INDEX[i];
                }
            }
            return macroMask;
        }

        // Global palette (>512 entries): unpack once and classify via cached BlockStateBase field
        storage.unpack(scratchIds);
        long macroMask = 0L;
        for (int i = 0; i < AcousticVoxel.SECTION_VOXEL_COUNT; i++) {
            short packed = AcousticMaterialClassifier.classify(palette.valueFor(scratchIds[i]));
            outVoxels[i] = packed;
            if (AcousticVoxel.isNonAir(packed)) {
                macroMask |= MACRO_BIT_FOR_INDEX[i];
            }
        }
        return macroMask;
    }

    private long bakeFallback(PalettedContainer<BlockState> states, short[] outVoxels) {
        long macroMask = 0L;
        for (int y = 0; y < 16; y++) {
            int yBase = y << 8;
            for (int z = 0; z < 16; z++) {
                int yzBase = yBase | (z << 4);
                for (int x = 0; x < 16; x++) {
                    int idx = yzBase | x;
                    short packed = AcousticMaterialClassifier.classify(states.get(x, y, z));
                    outVoxels[idx] = packed;
                    if (AcousticVoxel.isNonAir(packed)) {
                        macroMask |= MACRO_BIT_FOR_INDEX[idx];
                    }
                }
            }
        }
        return macroMask;
    }
}
