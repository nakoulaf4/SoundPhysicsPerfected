package com.redsmods.sound_physics_perfected.acoustic.mc;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.util.Arrays;

/**
 * Client-thread facade that bakes Minecraft chunks/sections and pushes deltas to WorldSyncQueue.
 * Enforces a strict 15x15 horizontal chunk window centered on the listener so distant chunks
 * (at render distances >= 9) can never wrap around and evict nearby chunks in the 16x32x16 toroidal grid.
 */
public final class ClientWorldBridge {
    private static final int WINDOW_HALF = 7; // 15x15 chunks fits collision-free in 16x16 XZ toroidal slots
    private static final SectionBaker BAKER = new SectionBaker();
    private static final WorldSyncQueue SYNC_QUEUE = new WorldSyncQueue();
    private static final boolean[] SLOT_OCCUPIED = new boolean[256];
    private static final long[] SLOT_CHUNK_KEY = new long[256];
    private static volatile boolean listenerCenterValid = false;
    private static volatile int listenerCenterChunkX = 0;
    private static volatile int listenerCenterChunkZ = 0;
    private static volatile ClientLevel trackedLevel = null;

    private ClientWorldBridge() {}

    public static WorldSyncQueue syncQueue() {
        return SYNC_QUEUE;
    }

    private static int xzSlot(int cx, int cz) {
        return ((cz & 15) << 4) | (cx & 15);
    }

    private static boolean isWithinWindow(int cx, int cz) {
        if (!listenerCenterValid) return false;
        return Math.abs(cx - listenerCenterChunkX) <= WINDOW_HALF
                && Math.abs(cz - listenerCenterChunkZ) <= WINDOW_HALF;
    }

    private static void resetTracking() {
        Arrays.fill(SLOT_OCCUPIED, false);
        listenerCenterValid = false;
    }

    public static void ensureLevelSynced(ClientLevel level, int listenerChunkX, int listenerChunkZ, int radiusChunks) {
        if (level == null) {
            if (trackedLevel != null) {
                trackedLevel = null;
                resetTracking();
                SYNC_QUEUE.requestClear();
            }
            return;
        }
        int r = Math.min(Math.max(radiusChunks, 3), WINDOW_HALF);
        if (level != trackedLevel) {
            trackedLevel = level;
            resetTracking();
            SYNC_QUEUE.requestClear();
        }
        listenerCenterChunkX = listenerChunkX;
        listenerCenterChunkZ = listenerChunkZ;
        listenerCenterValid = true;

        // Verify every loaded chunk in the collision-free window occupies its exact XZ toroidal slot.
        // Handles async chunk arrivals AND slot rotation as the player walks without ever aliasing.
        for (int cx = listenerChunkX - r; cx <= listenerChunkX + r; cx++) {
            for (int cz = listenerChunkZ - r; cz <= listenerChunkZ + r; cz++) {
                int slot = xzSlot(cx, cz);
                long key = ChunkPos.asLong(cx, cz);
                if (!SLOT_OCCUPIED[slot] || SLOT_CHUNK_KEY[slot] != key) {
                    LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
                    if (chunk != null) {
                        boolean replacingDifferentChunk = SLOT_OCCUPIED[slot] && SLOT_CHUNK_KEY[slot] != key;
                        SLOT_OCCUPIED[slot] = true;
                        SLOT_CHUNK_KEY[slot] = key;
                        uploadChunk(chunk, replacingDifferentChunk);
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
        if (level == null || pos == null || level != trackedLevel || !isWithinWindow(pos.x, pos.z)) return;
        LevelChunk chunk = level.getChunkSource().getChunkNow(pos.x, pos.z);
        if (chunk != null) {
            int slot = xzSlot(pos.x, pos.z);
            long key = pos.toLong();
            boolean replacingDifferentChunk = SLOT_OCCUPIED[slot] && SLOT_CHUNK_KEY[slot] != key;
            SLOT_OCCUPIED[slot] = true;
            SLOT_CHUNK_KEY[slot] = key;
            uploadChunk(chunk, replacingDifferentChunk);
        }
    }

    public static void onChunkLoaded(LevelChunk chunk) {
        if (chunk == null) return;
        uploadChunk(chunk, true);
    }

    private static void uploadChunk(LevelChunk chunk, boolean includeEmptySections) {
        ChunkPos pos = chunk.getPos();
        int minSectionY = getMinSectionY(chunk);
        LevelChunkSection[] sections = chunk.getSections();
        for (int i = 0; i < sections.length; i++) {
            bakeAndEnqueueSection(pos.x, minSectionY + i, pos.z, sections[i], includeEmptySections);
        }
    }

    public static void onSectionDirty(ClientLevel level, int sx, int sy, int sz) {
        if (level == null || level != trackedLevel || !isWithinWindow(sx, sz)) return;
        LevelChunk chunk = level.getChunkSource().getChunkNow(sx, sz);
        if (chunk == null) return;
        int minSectionY = getMinSectionY(chunk);
        int idx = sy - minSectionY;
        LevelChunkSection[] sections = chunk.getSections();
        if (idx >= 0 && idx < sections.length) {
            int slot = xzSlot(sx, sz);
            SLOT_OCCUPIED[slot] = true;
            SLOT_CHUNK_KEY[slot] = ChunkPos.asLong(sx, sz);
            bakeAndEnqueueSection(sx, sy, sz, sections[idx], true);
        }
    }

    private static void bakeAndEnqueueSection(int sx, int sy, int sz, LevelChunkSection section, boolean includeEmpty) {
        if (section == null || section.hasOnlyAir()) {
            if (includeEmpty) {
                SYNC_QUEUE.enqueueSectionUpload(sx, sy, sz, 0L, null);
            }
            return;
        }
        short[] voxels = SYNC_QUEUE.borrowVoxelArray();
        long macroMask = BAKER.bake(section, voxels);
        if (macroMask == 0L && !includeEmpty) {
            SYNC_QUEUE.returnVoxelArray(voxels);
            return;
        }
        SYNC_QUEUE.enqueueSectionUpload(sx, sy, sz, macroMask, voxels);
    }

    public static void onChunkUnloaded(ClientLevel level, LevelChunk chunk) {
        if (level == null || chunk == null || level != trackedLevel) return;
        ChunkPos pos = chunk.getPos();
        int slot = xzSlot(pos.x, pos.z);
        long key = pos.toLong();
        if (!SLOT_OCCUPIED[slot] || SLOT_CHUNK_KEY[slot] != key) {
            return;
        }
        SLOT_OCCUPIED[slot] = false;
        int minSectionY = getMinSectionY(chunk);
        int count = chunk.getSections().length;
        for (int i = 0; i < count; i++) {
            SYNC_QUEUE.enqueueSectionUnload(pos.x, minSectionY + i, pos.z);
        }
    }

    public static void onBlockUpdated(ClientLevel level, BlockPos pos, BlockState newState) {
        if (level == null || pos == null || level != trackedLevel) return;
        if (!isWithinWindow(pos.getX() >> 4, pos.getZ() >> 4)) return;
        short packed = AcousticMaterialClassifier.classify(newState);
        SYNC_QUEUE.enqueueBlockDelta(pos.getX(), pos.getY(), pos.getZ(), packed);
    }

    public static void onWorldDisconnect() {
        trackedLevel = null;
        resetTracking();
        SYNC_QUEUE.requestClear();
    }
}
