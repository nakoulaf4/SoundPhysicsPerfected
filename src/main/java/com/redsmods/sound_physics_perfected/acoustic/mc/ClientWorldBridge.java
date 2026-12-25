package com.redsmods.sound_physics_perfected.acoustic.mc;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

/**
 * Client-thread facade that bakes Minecraft chunks/sections and pushes deltas to WorldSyncQueue.
 * Tracks synced chunk keys so chunks arriving asynchronously after login or under chunk-mod hooks
 * are guaranteed to enter the acoustic toroidal voxel grid.
 */
public final class ClientWorldBridge {
    private static final SectionBaker BAKER = new SectionBaker();
    private static final WorldSyncQueue SYNC_QUEUE = new WorldSyncQueue();
    private static final LongOpenHashSet SYNCED_CHUNKS = new LongOpenHashSet(256);
    private static volatile ClientLevel trackedLevel = null;

    private ClientWorldBridge() {}

    public static WorldSyncQueue syncQueue() {
        return SYNC_QUEUE;
    }

    public static void ensureLevelSynced(ClientLevel level, int listenerChunkX, int listenerChunkZ, int radiusChunks) {
        if (level == null) {
            if (trackedLevel != null) {
                trackedLevel = null;
                SYNCED_CHUNKS.clear();
                SYNC_QUEUE.requestClear();
            }
            return;
        }
        int r = Math.min(Math.max(radiusChunks, 3), 7);
        if (level != trackedLevel) {
            trackedLevel = level;
            SYNCED_CHUNKS.clear();
            SYNC_QUEUE.requestClear();
        }

        // Verify every loaded chunk in radius r is synced (O(r^2) primitive hash lookup, ~1 us/tick).
        // Guarantees chunks that finished loading after tick 1 are never missed.
        for (int cx = listenerChunkX - r; cx <= listenerChunkX + r; cx++) {
            for (int cz = listenerChunkZ - r; cz <= listenerChunkZ + r; cz++) {
                long key = ChunkPos.asLong(cx, cz);
                if (!SYNCED_CHUNKS.contains(key)) {
                    LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
                    if (chunk != null) {
                        SYNCED_CHUNKS.add(key);
                        onChunkLoaded(chunk);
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
            SYNCED_CHUNKS.add(pos.toLong());
            onChunkLoaded(chunk);
        }
    }

    public static void onChunkLoaded(LevelChunk chunk) {
        if (chunk == null) return;
        ChunkPos pos = chunk.getPos();
        int minSectionY = getMinSectionY(chunk);
        LevelChunkSection[] sections = chunk.getSections();
        for (int i = 0; i < sections.length; i++) {
            bakeAndEnqueueSection(pos.x, minSectionY + i, pos.z, sections[i]);
        }
    }

    public static void onSectionDirty(ClientLevel level, int sx, int sy, int sz) {
        if (level == null || level != trackedLevel) return;
        LevelChunk chunk = level.getChunkSource().getChunkNow(sx, sz);
        if (chunk == null) return;
        int minSectionY = getMinSectionY(chunk);
        int idx = sy - minSectionY;
        LevelChunkSection[] sections = chunk.getSections();
        if (idx >= 0 && idx < sections.length) {
            SYNCED_CHUNKS.add(ChunkPos.asLong(sx, sz));
            bakeAndEnqueueSection(sx, sy, sz, sections[idx]);
        }
    }

    private static void bakeAndEnqueueSection(int sx, int sy, int sz, LevelChunkSection section) {
        if (section == null || section.hasOnlyAir()) {
            SYNC_QUEUE.enqueueSectionUpload(sx, sy, sz, 0L, null);
            return;
        }
        short[] voxels = SYNC_QUEUE.borrowVoxelArray();
        long macroMask = BAKER.bake(section, voxels);
        SYNC_QUEUE.enqueueSectionUpload(sx, sy, sz, macroMask, voxels);
    }

    public static void onChunkUnloaded(ClientLevel level, LevelChunk chunk) {
        if (level == null || chunk == null || level != trackedLevel) return;
        ChunkPos pos = chunk.getPos();
        SYNCED_CHUNKS.remove(pos.toLong());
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
        SYNCED_CHUNKS.clear();
        SYNC_QUEUE.requestClear();
    }
}
