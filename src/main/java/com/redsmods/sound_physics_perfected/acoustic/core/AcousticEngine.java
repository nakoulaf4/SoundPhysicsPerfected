package com.redsmods.sound_physics_perfected.acoustic.core;

import java.nio.ByteBuffer;

/**
 * Common acoustic raytracing & permeation engine contract implemented by both
 * NativeAcousticEngine (Rust + JNI via DirectByteBuffer) and JavaAcousticEngine (zero-allocation fallback).
 */
public interface AcousticEngine extends AutoCloseable {

    void uploadSection(int sx, int sy, int sz, long macroMask, ByteBuffer voxels4096);

    void uploadSectionsBatch(int count, ByteBuffer sectionsBatchBuf);

    void unloadSection(int sx, int sy, int sz);

    void updateBlocksBatch(int count, ByteBuffer blockDeltasBuf);

    void tickFrame(ByteBuffer frameInBuf, ByteBuffer frameOutBuf);

    void clearWorld();

    int getSimdTier();

    String getBackendName();

    boolean isNative();

    @Override
    void close();
}
