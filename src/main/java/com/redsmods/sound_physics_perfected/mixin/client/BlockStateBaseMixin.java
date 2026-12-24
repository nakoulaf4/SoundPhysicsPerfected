package com.redsmods.sound_physics_perfected.mixin.client;

import com.redsmods.sound_physics_perfected.acoustic.mc.AcousticBlockStateCache;
import net.minecraft.world.level.block.state.BlockBehaviour;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(BlockBehaviour.BlockStateBase.class)
public abstract class BlockStateBaseMixin implements AcousticBlockStateCache {
    @Unique
    private short spp$acousticPacked;

    @Unique
    private int spp$acousticCacheEpoch;

    @Override
    public short spp$getAcousticPacked() {
        return spp$acousticPacked;
    }

    @Override
    public int spp$getAcousticCacheEpoch() {
        return spp$acousticCacheEpoch;
    }

    @Override
    public void spp$setAcousticPacked(short packed, int epoch) {
        this.spp$acousticPacked = packed;
        this.spp$acousticCacheEpoch = epoch;
    }
}
