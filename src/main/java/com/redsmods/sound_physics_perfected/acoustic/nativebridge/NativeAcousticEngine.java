package com.redsmods.sound_physics_perfected.acoustic.nativebridge;

import com.redsmods.sound_physics_perfected.acoustic.core.AcousticEngine;
import com.redsmods.sound_physics_perfected.acoustic.core.AcousticProtocol;
import com.redsmods.sound_physics_perfected.acoustic.core.AcousticVoxel;

import java.lang.ref.Cleaner;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Zero-copy JNI implementation of AcousticEngine backed by Rust `spp-native`.
 * All data exchanges occur exclusively over preallocated DirectByteBuffers (`GetDirectBufferAddress`).
 * Native heap memory is deterministically freed on {@link #close()} with a {@link Cleaner} safety net.
 */
public final class NativeAcousticEngine implements AcousticEngine {
    private static final Cleaner CLEANER = Cleaner.create();

    private final AtomicLong handleRef;
    private final Cleaner.Cleanable cleanable;
    private final int simdTier;
    private final String backendName;

    private static final class NativeCleanup implements Runnable {
        private final AtomicLong handleRef;

        NativeCleanup(AtomicLong handleRef) {
            this.handleRef = handleRef;
        }

        @Override
        public void run() {
            long h = handleRef.getAndSet(0L);
            if (h != 0L) {
                nativeDestroy(h);
            }
        }
    }

    public NativeAcousticEngine(int gridRadiusSections, ByteBuffer materialLutBuf) {
        if (!NativeLoader.ensureLoaded()) {
            throw new UnsatisfiedLinkError("Native acoustic library unavailable: " + NativeLoader.getFailureReason());
        }
        ByteBuffer lut = materialLutBuf;
        if (lut == null) {
            lut = AcousticProtocol.allocateDirectLE(AcousticProtocol.MATERIAL_LUT_BYTES);
            AcousticVoxel.fillDefaultMaterialLut(lut);
        } else if (!lut.isDirect() || lut.capacity() < AcousticProtocol.MATERIAL_LUT_BYTES) {
            throw new IllegalArgumentException("materialLutBuf must be a DirectByteBuffer with capacity >= " + AcousticProtocol.MATERIAL_LUT_BYTES);
        }
        long handle = nativeCreate(gridRadiusSections, lut);
        if (handle == 0L) {
            throw new IllegalStateException("nativeCreate returned null handle");
        }
        this.handleRef = new AtomicLong(handle);
        this.cleanable = CLEANER.register(this, new NativeCleanup(this.handleRef));
        this.simdTier = nativeGetSimdTier(handle);
        this.backendName = AcousticProtocol.simdTierName(this.simdTier);
    }

    public NativeAcousticEngine() {
        this(8, null);
    }

    @Override
    public void uploadSection(int sx, int sy, int sz, long macroMask, ByteBuffer voxels4096) {
        long h = handleRef.get();
        if (h == 0L) return;
        if (macroMask != 0L && (voxels4096 == null || !voxels4096.isDirect())) {
            throw new IllegalArgumentException("voxels4096 must be a DirectByteBuffer when macroMask != 0");
        }
        nativeUploadSection(h, sx, sy, sz, macroMask, voxels4096);
    }

    @Override
    public void uploadSectionsBatch(int count, ByteBuffer sectionsBatchBuf) {
        long h = handleRef.get();
        if (h == 0L || count <= 0) return;
        if (sectionsBatchBuf == null || !sectionsBatchBuf.isDirect()) {
            throw new IllegalArgumentException("sectionsBatchBuf must be a DirectByteBuffer");
        }
        nativeUploadSectionsBatch(h, count, sectionsBatchBuf);
    }

    @Override
    public void unloadSection(int sx, int sy, int sz) {
        long h = handleRef.get();
        if (h == 0L) return;
        nativeUnloadSection(h, sx, sy, sz);
    }

    @Override
    public void updateBlocksBatch(int count, ByteBuffer blockDeltasBuf) {
        long h = handleRef.get();
        if (h == 0L || count <= 0) return;
        if (blockDeltasBuf == null || !blockDeltasBuf.isDirect()) {
            throw new IllegalArgumentException("blockDeltasBuf must be a DirectByteBuffer");
        }
        nativeUpdateBlocksBatch(h, count, blockDeltasBuf);
    }

    @Override
    public void tickFrame(ByteBuffer frameInBuf, ByteBuffer frameOutBuf) {
        long h = handleRef.get();
        if (h == 0L) {
            if (frameOutBuf != null && frameOutBuf.capacity() >= 8) {
                frameOutBuf.putInt(AcousticProtocol.OUT_STATUS_CODE, AcousticProtocol.STATUS_ERR_INVALID_HANDLE);
            }
            return;
        }
        if (frameInBuf == null || !frameInBuf.isDirect() || frameOutBuf == null || !frameOutBuf.isDirect()) {
            throw new IllegalArgumentException("frameInBuf and frameOutBuf must be DirectByteBuffers");
        }
        nativeTickFrame(h, frameInBuf, frameOutBuf);
    }

    @Override
    public void clearWorld() {
        long h = handleRef.get();
        if (h != 0L) {
            nativeClearWorld(h);
        }
    }

    @Override
    public int getSimdTier() {
        return simdTier;
    }

    @Override
    public String getBackendName() {
        return backendName;
    }

    @Override
    public boolean isNative() {
        return true;
    }

    @Override
    public void close() {
        cleanable.clean();
    }

    private static native long nativeCreate(int gridRadiusSections, ByteBuffer materialLutBuf);

    private static native void nativeDestroy(long handle);

    private static native void nativeClearWorld(long handle);

    private static native void nativeUploadSection(long handle, int sx, int sy, int sz, long macroMask, ByteBuffer voxels4096);

    private static native void nativeUploadSectionsBatch(long handle, int count, ByteBuffer sectionsBatchBuf);

    private static native void nativeUnloadSection(long handle, int sx, int sy, int sz);

    private static native void nativeUpdateBlocksBatch(long handle, int count, ByteBuffer blockDeltasBuf);

    private static native int nativeTickFrame(long handle, ByteBuffer frameInBuf, ByteBuffer frameOutBuf);

    private static native int nativeGetSimdTier(long handle);
}
