package com.redsmods.sound_physics_perfected.acoustic.mc;

import com.redsmods.sound_physics_perfected.acoustic.core.AcousticEngine;
import com.redsmods.sound_physics_perfected.acoustic.core.AcousticProtocol;
import com.redsmods.sound_physics_perfected.acoustic.core.AcousticVoxel;

import java.nio.ByteBuffer;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lock-free synchronization queue from the Minecraft client thread to the dedicated audio-raytrace worker.
 * Pools section short[4096] arrays to avoid GC churn, batches section uploads & block deltas into preallocated
 * DirectByteBuffers so at most 1 JNI batch call is issued per category per tick.
 */
public final class WorldSyncQueue {
    public static final int MAX_BATCH_SECTIONS = 64;
    public static final int MAX_BATCH_DELTAS = 2048;

    public static final class SectionOp {
        public int sx, sy, sz;
        public long macroMask;
        public boolean unload;
        public short[] voxels; // null if unload or empty air section
    }

    public static final class BlockDeltaOp {
        public int x, y, z;
        public short packed;
    }

    private final ConcurrentLinkedQueue<SectionOp> sectionQueue = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<SectionOp> sectionOpPool = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<short[]> voxelArrayPool = new ConcurrentLinkedQueue<>();

    private final ConcurrentLinkedQueue<BlockDeltaOp> deltaQueue = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<BlockDeltaOp> deltaOpPool = new ConcurrentLinkedQueue<>();

    private final AtomicBoolean clearRequested = new AtomicBoolean(false);

    // Preallocated off-heap DirectByteBuffers owned exclusively by the worker thread
    private final ByteBuffer sectionBatchBuf = AcousticProtocol.allocateDirectLE(
            MAX_BATCH_SECTIONS * AcousticProtocol.SECTION_BATCH_STRIDE);
    private final ByteBuffer deltaBatchBuf = AcousticProtocol.allocateDirectLE(
            MAX_BATCH_DELTAS * AcousticProtocol.BLOCK_DELTA_STRIDE);

    public short[] borrowVoxelArray() {
        short[] arr = voxelArrayPool.poll();
        return arr != null ? arr : new short[AcousticVoxel.SECTION_VOXEL_COUNT];
    }

    public void returnVoxelArray(short[] arr) {
        if (arr != null && voxelArrayPool.size() < 256) {
            voxelArrayPool.offer(arr);
        }
    }

    public void enqueueSectionUpload(int sx, int sy, int sz, long macroMask, short[] ownedVoxelsOrNull) {
        SectionOp op = sectionOpPool.poll();
        if (op == null) op = new SectionOp();
        op.sx = sx;
        op.sy = sy;
        op.sz = sz;
        op.macroMask = macroMask;
        op.unload = false;
        op.voxels = (macroMask == 0L) ? null : ownedVoxelsOrNull;
        if (macroMask == 0L && ownedVoxelsOrNull != null) {
            returnVoxelArray(ownedVoxelsOrNull);
        }
        sectionQueue.offer(op);
    }

    public void enqueueSectionUnload(int sx, int sy, int sz) {
        SectionOp op = sectionOpPool.poll();
        if (op == null) op = new SectionOp();
        op.sx = sx;
        op.sy = sy;
        op.sz = sz;
        op.macroMask = 0L;
        op.unload = true;
        op.voxels = null;
        sectionQueue.offer(op);
    }

    public void enqueueBlockDelta(int x, int y, int z, short packed) {
        BlockDeltaOp op = deltaOpPool.poll();
        if (op == null) op = new BlockDeltaOp();
        op.x = x;
        op.y = y;
        op.z = z;
        op.packed = packed;
        deltaQueue.offer(op);
    }

    public void requestClear() {
        clearRequested.set(true);
        SectionOp op;
        while ((op = sectionQueue.poll()) != null) {
            if (op.voxels != null) returnVoxelArray(op.voxels);
            op.voxels = null;
            if (sectionOpPool.size() < 512) sectionOpPool.offer(op);
        }
        BlockDeltaOp d;
        while ((d = deltaQueue.poll()) != null) {
            if (deltaOpPool.size() < 2048) deltaOpPool.offer(d);
        }
    }

    /**
     * Drains pending world mutations on the worker thread into the AcousticEngine using batched DirectByteBuffer calls.
     */
    public void drainToEngine(AcousticEngine engine) {
        if (clearRequested.getAndSet(false)) {
            engine.clearWorld();
        }

        // 1. Drain section uploads in batches (unloads flushed in order so ordering is preserved)
        int batchCount = 0;
        SectionOp op;
        while ((op = sectionQueue.poll()) != null) {
            if (op.unload) {
                if (batchCount > 0) {
                    engine.uploadSectionsBatch(batchCount, sectionBatchBuf);
                    batchCount = 0;
                }
                engine.unloadSection(op.sx, op.sy, op.sz);
            } else {
                int base = batchCount * AcousticProtocol.SECTION_BATCH_STRIDE;
                sectionBatchBuf.putInt(base, op.sx);
                sectionBatchBuf.putInt(base + 4, op.sy);
                sectionBatchBuf.putInt(base + 8, op.sz);
                boolean hasPayload = op.macroMask != 0L && op.voxels != null;
                sectionBatchBuf.putInt(base + 12, hasPayload ? 1 : 0);
                sectionBatchBuf.putLong(base + 16, hasPayload ? op.macroMask : 0L);
                if (hasPayload) {
                    int voxelBase = base + AcousticProtocol.SECTION_BATCH_HEADER_BYTES;
                    short[] v = op.voxels;
                    for (int i = 0; i < AcousticVoxel.SECTION_VOXEL_COUNT; i++) {
                        sectionBatchBuf.putShort(voxelBase + (i << 1), v[i]);
                    }
                    returnVoxelArray(v);
                }
                batchCount++;
                if (batchCount == MAX_BATCH_SECTIONS) {
                    engine.uploadSectionsBatch(batchCount, sectionBatchBuf);
                    batchCount = 0;
                }
            }
            op.voxels = null;
            if (sectionOpPool.size() < 512) {
                sectionOpPool.offer(op);
            }
        }
        if (batchCount > 0) {
            engine.uploadSectionsBatch(batchCount, sectionBatchBuf);
        }

        // 2. Drain point block updates in batches
        int deltaCount = 0;
        BlockDeltaOp d;
        while ((d = deltaQueue.poll()) != null) {
            AcousticProtocol.writeBlockDelta(deltaBatchBuf, deltaCount, d.x, d.y, d.z, d.packed);
            deltaCount++;
            if (deltaOpPool.size() < 2048) {
                deltaOpPool.offer(d);
            }
            if (deltaCount == MAX_BATCH_DELTAS) {
                engine.updateBlocksBatch(deltaCount, deltaBatchBuf);
                deltaCount = 0;
            }
        }
        if (deltaCount > 0) {
            engine.updateBlocksBatch(deltaCount, deltaBatchBuf);
        }
    }
}
