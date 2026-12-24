package com.redsmods.sound_physics_perfected.acoustic.mc;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

/**
 * Client-thread facade that bakes Minecraft chunks/sections and pushes deltas to WorldSyncQueue.
 * Never called from the audio-raytrace worker thread.
 */
public final class ClientWorldBridge {
    private static final SectionBaker BAKER = new SectionBaker();
    private static final WorldSyncQueue SYNC_QUEUE = new WorldSyncQueue();
    private static volatile ClientLevel trackedLevel = null;
    private static int lastCenterChunkX = Integer.MIN_VALUE;
    private static int lastCenterChunkZ = Integer.MIN_VALUE;

    private ClientWorldBridge() {}

    public static WorldSyncQueue syncQueue() {
        return SYNC_QUEUE;
    }

    public static void ensureLevelSynced(ClientLevel level, int listenerChunkX, int listenerChunkZ, int radiusChunks) {
        if (level == null) {
            if (trackedLevel != null) {
                trackedLevel = null;
                lastCenterChunkX = Integer.MIN_VALUE;
                lastCenterChunkZ = Integer.MIN_VALUE;
                SYNC_QUEUE.requestClear();
            }
            return;
        }
        int r = Math.min(Math.max(radiusChunks, 2), 7);
        if (level != trackedLevel) {
            trackedLevel = level;
            lastCenterChunkX = listenerChunkX;
            lastCenterChunkZ = listenerChunkZ;
            SYNC_QUEUE.requestClear();
            for (int cx = listenerChunkX - r; cx <= listenerChunkX + r; cx++) {
                for (int cz = listenerChunkZ - r; cz <= listenerChunkZ + r; cz++) {
                    LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
                    if (chunk != null) {
                        onChunkLoaded(chunk);
                    }
                }
            }
            return;
        }

        // Incremental boundary-layer sync when listener crosses a chunk border
        if (listenerChunkX != lastCenterChunkX || listenerChunkZ != lastCenterChunkZ) {
            int oldX = lastCenterChunkX;
            int oldZ = lastCenterChunkZ;
            lastCenterChunkX = listenerChunkX;
            lastCenterChunkZ = listenerChunkZ;
            for (int cx = listenerChunkX - r; cx <= listenerChunkX + r; cx++) {
                for (int cz = listenerChunkZ - r; cz <= listenerChunkZ + r; cz++) {
                    boolean wasInside = Math.abs(cx - oldX) <= r && Math.abs(cz - oldZ) <= r;
                    if (!wasInside) {
                        LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
                        if (chunk != null) {
                            onChunkLoaded(chunk);
                        }
                    }
                }
            }
        }
    }

    private static int getMinSectionY(LevelChunk chunk) {
        //? if >=1.21.2 {
        /*return chunk.getMinSectionY();*/
        //?} else {
        return chunk.getMinSection();
        //?}
    }

    public static void onChunkLoaded(ClientLevel level, ChunkPos pos) {
        if (level == null || pos == null || level != trackedLevel) return;
        LevelChunk chunk = level.getChunkSource().getChunkNow(pos.x, pos.z);
        if (chunk != null) {
            onChunkLoaded(chunk);
        }
    }

    public static void onChunkLoaded(LevelChunk chunk) {
        if (chunk == null) return;
        ChunkPos pos = chunk.getPos();
        int minSectionY = getMinSectionY(chunk);
        LevelChunkSection[] sections = chunk.getSections();
        for (int i = 0; i < sections.length; i++) {
            LevelChunkSection section = sections[i];
            int sy = minSectionY + i;
            if (section == null || section.hasOnlyAir()) {
                SYNC_QUEUE.enqueueSectionUpload(pos.x, sy, pos.z, 0L, null);
                continue;
            }
            short[] voxels = SYNC_QUEUE.borrowVoxelArray();
            long macroMask = BAKER.bake(section, voxels);
            SYNC_QUEUE.enqueueSectionUpload(pos.x, sy, pos.z, macroMask, voxels);
        }
    }

    public static void onChunkUnloaded(ClientLevel level, LevelChunk chunk) {
        if (level == null || chunk == null || level != trackedLevel) return;
        ChunkPos pos = chunk.getPos();
        int minSectionY = getMinSectionY(chunk);
        int count = chunk.getSections().length;
        for (int i = 0; i < count; i++) {
            SYNC_QUEUE.enqueueSectionUnload(pos.x, minSectionY + i, pos.z);
        }
    }

    public static void onBlockUpdated(ClientLevel level, BlockPos pos, BlockState newState) {
        if (level == null || pos == null || level != trackedLevel) return;
        short packed = AcousticMaterialClassifier.classify(newState);
        SYNC_QUEUE.enqueueBlockDelta(pos.getX(), pos.getY(), pos.getZ(), packed);
    }

    public static void onWorldDisconnect() {
        trackedLevel = null;
        lastCenterChunkX = Integer.MIN_VALUE;
        lastCenterChunkZ = Integer.MIN_VALUE;
        SYNC_QUEUE.requestClear();
    }
}
