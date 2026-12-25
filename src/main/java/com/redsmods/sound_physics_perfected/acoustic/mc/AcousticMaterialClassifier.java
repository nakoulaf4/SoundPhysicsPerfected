package com.redsmods.sound_physics_perfected.acoustic.mc;

import com.redsmods.sound_physics_perfected.acoustic.core.AcousticVoxel;
import com.redsmods.sound_physics_perfected.config.Config;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.IronBarsBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.material.FluidState;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Classifies Minecraft BlockStates into packed 16-bit acoustic voxels and caches the result directly
 * on BlockStateBase (via BlockStateBaseMixin) with O(1) epoch invalidation on config reloads.
 */
public final class AcousticMaterialClassifier {
    private static final AtomicInteger CONFIG_EPOCH = new AtomicInteger(1);

    private AcousticMaterialClassifier() {}

    public static void invalidateCache() {
        CONFIG_EPOCH.incrementAndGet();
    }

    public static int currentEpoch() {
        return CONFIG_EPOCH.get();
    }

    public static short classify(BlockState state) {
        if (state == null || state.isAir()) {
            return AcousticVoxel.AIR;
        }
        int epoch = CONFIG_EPOCH.get();
        if (state instanceof AcousticBlockStateCache cache) {
            if (cache.spp$getAcousticCacheEpoch() == epoch) {
                return cache.spp$getAcousticPacked();
            }
            short packed = computePacked(state);
            cache.spp$setAcousticPacked(packed, epoch);
            return packed;
        }
        return computePacked(state);
    }

    private static short computePacked(BlockState state) {
        Block block = state.getBlock();
        Config cfg = Config.getInstance();

        if (block == Blocks.BARRIER && cfg != null && cfg.barrierAsAir) {
            return AcousticVoxel.pack(AcousticVoxel.MAT_AIR, AcousticVoxel.MAT_AIR,
                    AcousticVoxel.SHAPE_AIR, false, false, AcousticVoxel.CUSTOM_BARRIER);
        }
        // Jukebox & zero-occlusion non-solid decorative blocks (matching SPR OcclusionConfig)
        if (block == Blocks.JUKEBOX || block == Blocks.LADDER || block == Blocks.SCAFFOLDING
                || block == Blocks.VINE || block == Blocks.GLOW_LICHEN) {
            return AcousticVoxel.AIR;
        }

        // Fluids (water / lava)
        FluidState fluid = state.getFluidState();
        if (!fluid.isEmpty() && state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty()) {
            int mat = fluid.is(FluidTags.LAVA) ? AcousticVoxel.MAT_LAVA : AcousticVoxel.MAT_WATER;
            return AcousticVoxel.pack(mat, mat, AcousticVoxel.SHAPE_FLUID, true, false, AcousticVoxel.CUSTOM_NONE);
        }

        // Shape class determination
        int shapeClass = classifyShape(state, block);
        if (shapeClass == AcousticVoxel.SHAPE_AIR) {
            if (state.is(BlockTags.LEAVES) || block == Blocks.COBWEB) {
                return AcousticVoxel.pack(AcousticVoxel.MAT_FOLIAGE, AcousticVoxel.MAT_FOLIAGE,
                        AcousticVoxel.SHAPE_PARTIAL, true, false, AcousticVoxel.CUSTOM_NONE);
            }
            return AcousticVoxel.AIR;
        }

        // Material determination
        int customFlags = AcousticVoxel.CUSTOM_NONE;
        int matIdx = classifyMaterial(state, block, cfg);
        if (state.is(BlockTags.DAMPENS_VIBRATIONS) || state.is(BlockTags.OCCLUDES_VIBRATION_SIGNALS)) {
            customFlags = AcousticVoxel.CUSTOM_VIBRATION_DAMPENER;
        }

        boolean solidOccluder = true;
        boolean reflective = shapeClass != AcousticVoxel.SHAPE_FLUID && matIdx != AcousticVoxel.MAT_FOLIAGE;
        return AcousticVoxel.pack(matIdx, matIdx, shapeClass, solidOccluder, reflective, customFlags);
    }

    private static int classifyShape(BlockState state, Block block) {
        if (state.is(BlockTags.SLABS) && state.hasProperty(SlabBlock.TYPE)) {
            SlabType type = state.getValue(SlabBlock.TYPE);
            if (type == SlabType.BOTTOM) return AcousticVoxel.SHAPE_BOTTOM_SLAB;
            if (type == SlabType.TOP) return AcousticVoxel.SHAPE_TOP_SLAB;
            return AcousticVoxel.SHAPE_FULL_CUBE;
        }
        if (state.is(BlockTags.DOORS) || state.is(BlockTags.TRAPDOORS) || block instanceof IronBarsBlock) {
            return AcousticVoxel.SHAPE_THIN_PANE;
        }
        if (state.is(BlockTags.STAIRS) || state.is(BlockTags.FENCES) || state.is(BlockTags.WALLS)
                || state.is(BlockTags.FENCE_GATES)) {
            return AcousticVoxel.SHAPE_PARTIAL;
        }
        if (state.is(BlockTags.LEAVES)) {
            return AcousticVoxel.SHAPE_PARTIAL;
        }
        try {
            if (state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)) {
                return AcousticVoxel.SHAPE_FULL_CUBE;
            }
            if (state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty()) {
                return AcousticVoxel.SHAPE_AIR;
            }
        } catch (Exception ignored) {
            // Some modded blocks query level context in getCollisionShape; treat opaque occluders as full cube.
            if (state.canOcclude()) {
                return AcousticVoxel.SHAPE_FULL_CUBE;
            }
            return AcousticVoxel.SHAPE_AIR;
        }
        return AcousticVoxel.SHAPE_PARTIAL;
    }

    private static int classifyMaterial(BlockState state, Block block, Config cfg) {
        if (state.is(BlockTags.WOOL) || state.is(BlockTags.DAMPENS_VIBRATIONS)
                || state.is(BlockTags.OCCLUDES_VIBRATION_SIGNALS)) {
            return AcousticVoxel.MAT_WOOL;
        }
        if (state.is(BlockTags.WOOL_CARPETS) || state.is(BlockTags.SNOW)) {
            return AcousticVoxel.MAT_CLOTH_SNOW;
        }
        if (state.is(BlockTags.LEAVES)) {
            return AcousticVoxel.MAT_FOLIAGE;
        }
        if (state.is(BlockTags.IMPERMEABLE) || state.is(BlockTags.ICE)) {
            return AcousticVoxel.MAT_GLASS;
        }
        if (state.is(BlockTags.LOGS) || state.is(BlockTags.PLANKS) || state.is(BlockTags.WOODEN_SLABS)
                || state.is(BlockTags.WOODEN_STAIRS) || state.is(BlockTags.WOODEN_DOORS)
                || state.is(BlockTags.WOODEN_FENCES)) {
            return AcousticVoxel.MAT_WOOD;
        }
        if (state.is(BlockTags.DIRT) || state.is(BlockTags.SAND)) {
            return AcousticVoxel.MAT_DIRT;
        }
        if (state.is(BlockTags.TERRACOTTA)) {
            return AcousticVoxel.MAT_CLAY;
        }
        if (block == Blocks.SPONGE || block == Blocks.WET_SPONGE) {
            return AcousticVoxel.MAT_WOOL;
        }
        if (block == Blocks.HAY_BLOCK || block == Blocks.MOSS_BLOCK || block == Blocks.HONEY_BLOCK
                || block == Blocks.SCULK || block == Blocks.SCULK_CATALYST) {
            return AcousticVoxel.MAT_SOFT_ORGANIC;
        }
        if (block == Blocks.NETHERRACK || block == Blocks.CRIMSON_NYLIUM || block == Blocks.WARPED_NYLIUM) {
            return AcousticVoxel.MAT_CLAY;
        }

        // SoundType heuristic (fast, works across vanilla & modded blocks)
        SoundType soundType = state.getSoundType();
        if (soundType == SoundType.AMETHYST || soundType == SoundType.DEEPSLATE
                || soundType == SoundType.DEEPSLATE_BRICKS || soundType == SoundType.DEEPSLATE_TILES
                || soundType == SoundType.TUFF || soundType == SoundType.BASALT
                || soundType == SoundType.CALCITE || soundType == SoundType.DRIPSTONE_BLOCK
                || soundType == SoundType.NETHER_BRICKS) {
            return AcousticVoxel.MAT_HARD_STONE;
        }
        if (soundType == SoundType.GLASS) {
            return AcousticVoxel.MAT_GLASS;
        }
        if (soundType == SoundType.WOOL) {
            return AcousticVoxel.MAT_WOOL;
        }
        if (soundType == SoundType.SNOW || soundType == SoundType.POWDER_SNOW) {
            return AcousticVoxel.MAT_CLOTH_SNOW;
        }
        if (soundType == SoundType.WOOD || soundType == SoundType.BAMBOO_WOOD || soundType == SoundType.CHERRY_WOOD) {
            return AcousticVoxel.MAT_WOOD;
        }
        if (soundType == SoundType.METAL || soundType == SoundType.COPPER || soundType == SoundType.ANVIL
                || soundType == SoundType.NETHERITE_BLOCK || soundType == SoundType.CHAIN) {
            return AcousticVoxel.MAT_METAL;
        }
        if (soundType == SoundType.GRASS || soundType == SoundType.GRAVEL || soundType == SoundType.SAND
                || soundType == SoundType.SOUL_SAND || soundType == SoundType.SOUL_SOIL) {
            return AcousticVoxel.MAT_DIRT;
        }
        if (soundType == SoundType.MOSS || soundType == SoundType.MOSS_CARPET) {
            return AcousticVoxel.MAT_SOFT_ORGANIC;
        }

        // Explosion resistance fallback (mirrors SPP useExplosionResistance)
        boolean useExp = cfg == null || cfg.useExplosionResistance;
        if (useExp) {
            float blast = block.getExplosionResistance();
            if (blast >= 100.0f) return AcousticVoxel.MAT_OBSIDIAN;
            if (blast >= 9.0f) return AcousticVoxel.MAT_HARD_STONE;
            if (blast >= 5.0f) return AcousticVoxel.MAT_STONE;
            if (blast >= 2.5f) return AcousticVoxel.MAT_CLAY;
            if (blast >= 1.2f) return AcousticVoxel.MAT_WOOD;
            if (blast >= 0.4f) return AcousticVoxel.MAT_DIRT;
            return AcousticVoxel.MAT_FOLIAGE;
        }
        return AcousticVoxel.MAT_STONE;
    }
}
