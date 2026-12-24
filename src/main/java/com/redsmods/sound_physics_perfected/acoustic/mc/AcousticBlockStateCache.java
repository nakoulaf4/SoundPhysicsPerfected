package com.redsmods.sound_physics_perfected.acoustic.mc;

/**
 * Duck interface injected onto BlockBehaviour.BlockStateBase for O(1) zero-allocation acoustic voxel caching.
 */
public interface AcousticBlockStateCache {
    short spp$getAcousticPacked();

    int spp$getAcousticCacheEpoch();

    void spp$setAcousticPacked(short packed, int epoch);
}
