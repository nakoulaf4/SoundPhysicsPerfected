package com.redsmods.sound_physics_perfected.acoustic.core;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Locked Little-Endian 8-byte-aligned binary ABI contract shared between JVM DirectByteBuffers and Rust spp-native.
 * Any change here MUST be mirrored identically in native/spp-native/src/protocol.rs.
 */
public final class AcousticProtocol {
    private AcousticProtocol() {}

    public static final int ABI_VERSION = 2;
    public static final int MAX_SOURCES = 512;

    // Buffer sizes & strides (all multiples of 8 bytes)
    public static final int MATERIAL_LUT_BYTES = 256; // 4 * 16 * f32
    public static final int SECTION_VOXELS_BYTES = AcousticVoxel.SECTION_VOXEL_COUNT * 2; // 8192 bytes
    public static final int SECTION_BATCH_HEADER_BYTES = 24;
    public static final int SECTION_BATCH_STRIDE = SECTION_BATCH_HEADER_BYTES + SECTION_VOXELS_BYTES; // 8216 bytes
    public static final int BLOCK_DELTA_STRIDE = 16; // i32 x, i32 y, i32 z, u16 packed, u16 reserved

    public static final int FRAME_IN_HEADER_BYTES = 128;
    public static final int SOURCE_IN_STRIDE = 32;
    public static final int FRAME_OUT_HEADER_BYTES = 128;
    public static final int SOURCE_OUT_STRIDE = 72;

    // FrameIn header offsets
    public static final int IN_ABI_VERSION = 0;
    public static final int IN_SOURCE_COUNT = 4;
    public static final int IN_TICK_INDEX = 8;
    public static final int IN_LISTENER_X = 16;
    public static final int IN_LISTENER_Y = 20;
    public static final int IN_LISTENER_Z = 24;
    public static final int IN_LISTENER_FLAGS = 28;
    public static final int IN_LOOK_X = 32;
    public static final int IN_LOOK_Y = 36;
    public static final int IN_LOOK_Z = 40;
    public static final int IN_MAX_RAY_DIST = 44;
    public static final int IN_RAYS_PER_TICK = 48;
    public static final int IN_MAX_BOUNCES = 52;
    public static final int IN_BLOCK_ABSORPTION = 56;
    public static final int IN_OCCLUSION_VARIATION = 60;
    public static final int IN_MAX_OCCLUSION = 64;
    public static final int IN_EMA_ALPHA = 68;
    public static final int IN_CACHE_TTL_TICKS = 72;
    public static final int IN_REVERB_DISTANCE = 76;
    public static final int IN_GLOBAL_REVERB_INTENSITY = 80;
    public static final int IN_REVERB_ATTENUATION_DIST = 84;
    public static final int IN_UNDERWATER_FILTER = 88;
    public static final int IN_NON_FULL_OCCLUSION_FACTOR = 92;
    public static final int IN_SOUND_SPEED = 96;
    public static final int IN_RT60_SABINE_CONSTANT = 100;
    public static final int IN_SOURCE_RAYS = 104;
    public static final int IN_SOURCE_BOUNCES = 108;
    public static final int IN_RNG_SEED = 112;
    public static final int IN_DIRECTION_SLERP_RATE = 120;
    public static final int IN_RESERVED_FLAGS = 124;

    // FrameIn listener_flags bits
    public static final int LISTENER_FLAG_UNDERWATER = 1;
    public static final int LISTENER_FLAG_PERMEATION = 1 << 1;
    public static final int LISTENER_FLAG_REVERB = 1 << 2;
    public static final int LISTENER_FLAG_RESET_EMA = 1 << 3;

    // FrameIn reserved_flags bits
    public static final int ENGINE_FLAG_DISABLE_AMORTIZATION = 1;
    public static final int ENGINE_FLAG_DISABLE_CACHE = 1 << 1;
    public static final int ENGINE_FLAG_STRICT_OCCLUSION = 1 << 2;
    public static final int ENGINE_FLAG_DISABLE_DIRECTION_EVAL = 1 << 3;
    public static final int ENGINE_FLAG_SKIP_LISTENER_PASS = 1 << 4;

    // SourceIn field offsets (relative to record start)
    public static final int SRC_IN_ID = 0;       // u64
    public static final int SRC_IN_X = 8;        // f32
    public static final int SRC_IN_Y = 12;       // f32
    public static final int SRC_IN_Z = 16;       // f32
    public static final int SRC_IN_MAX_DIST = 20;// f32
    public static final int SRC_IN_FLAGS = 24;   // u32
    public static final int SRC_IN_RESERVED = 28;// u32

    public static final int SRC_FLAG_SKIP_LOCAL_PROBE = 1;
    public static final int SRC_FLAG_VOICECHAT = 1 << 1;
    public static final int SRC_FLAG_FORCE_REFRESH = 1 << 2;
    public static final int SRC_FLAG_BLOCK_SOUND = 1 << 3;
    public static final int SRC_FLAG_NO_REDIRECT = 1 << 4;
    public static final int SRC_FLAG_REDIRECT_NON_OCCLUDED = 1 << 5;

    // FrameOut header offsets
    public static final int OUT_ABI_VERSION = 0;
    public static final int OUT_STATUS_CODE = 4;
    public static final int OUT_PROCESSED_SOURCES = 8;
    public static final int OUT_LOADED_SECTIONS = 12;
    public static final int OUT_CACHE_HITS = 16;
    public static final int OUT_CACHE_MISSES = 20;
    public static final int OUT_SIMD_TIER = 24;
    public static final int OUT_LAST_TICK_NANOS = 28;
    public static final int OUT_DECAY_TIME = 32;
    public static final int OUT_DECAY_HF_RATIO = 36;
    public static final int OUT_DECAY_LF_RATIO = 40;
    public static final int OUT_DENSITY = 44;
    public static final int OUT_DIFFUSION = 48;
    public static final int OUT_GAIN = 52;
    public static final int OUT_GAIN_HF = 56;
    public static final int OUT_GAIN_LF = 60;
    public static final int OUT_REFLECTIONS_GAIN = 64;
    public static final int OUT_REFLECTIONS_DELAY = 68;
    public static final int OUT_LATE_REVERB_GAIN = 72;
    public static final int OUT_LATE_REVERB_DELAY = 76;
    public static final int OUT_AIR_ABSORPTION_GAIN_HF = 80;
    public static final int OUT_ROOM_ROLLOFF_FACTOR = 84;
    public static final int OUT_ECHO_TIME = 88;
    public static final int OUT_ECHO_DEPTH = 92;
    public static final int OUT_MODULATION_TIME = 96;
    public static final int OUT_MODULATION_DEPTH = 100;
    public static final int OUT_HF_REFERENCE = 104;
    public static final int OUT_LF_REFERENCE = 108;
    public static final int OUT_SKY_RATIO = 112;
    public static final int OUT_MEAN_FREE_PATH = 116;
    public static final int OUT_AVG_ABSORPTION = 120;
    public static final int OUT_LISTENER_ENCLOSURE = 124;

    // SourceOut field offsets (relative to record start, 72 bytes, 8-byte aligned)
    public static final int SRC_OUT_ID = 0;               // u64
    public static final int SRC_OUT_DIRECT_GAIN = 8;      // f32
    public static final int SRC_OUT_DIRECT_GAIN_HF = 12;  // f32
    public static final int SRC_OUT_SEND_GAIN_0 = 16;     // f32
    public static final int SRC_OUT_SEND_GAIN_1 = 20;     // f32
    public static final int SRC_OUT_SEND_GAIN_2 = 24;     // f32
    public static final int SRC_OUT_SEND_GAIN_3 = 28;     // f32
    public static final int SRC_OUT_SEND_CUTOFF_0 = 32;   // f32
    public static final int SRC_OUT_SEND_CUTOFF_1 = 36;   // f32
    public static final int SRC_OUT_SEND_CUTOFF_2 = 40;   // f32
    public static final int SRC_OUT_SEND_CUTOFF_3 = 44;   // f32
    public static final int SRC_OUT_VIRTUAL_X = 48;       // f32
    public static final int SRC_OUT_VIRTUAL_Y = 52;       // f32
    public static final int SRC_OUT_VIRTUAL_Z = 56;       // f32
    public static final int SRC_OUT_OCCLUSION = 60;       // f32
    public static final int SRC_OUT_SHARED_AIRSPACE = 64; // f32
    public static final int SRC_OUT_FLAGS = 68;           // u32

    public static final int SRC_OUT_FLAG_REDIRECTED = 1;
    public static final int SRC_OUT_FLAG_UNDERWATER = 1 << 1;

    // Status codes
    public static final int STATUS_OK = 0;
    public static final int STATUS_ERR_INVALID_HANDLE = 1;
    public static final int STATUS_ERR_ABI_MISMATCH = 2;
    public static final int STATUS_ERR_BUFFER_TOO_SMALL = 3;
    public static final int STATUS_ERR_INVALID_INPUT = 4;
    public static final int STATUS_ERR_INTERNAL_PANIC = 5;

    // SIMD tier identifiers
    public static final int SIMD_JAVA_FALLBACK = 0;
    public static final int SIMD_RUST_SCALAR = 1;
    public static final int SIMD_RUST_4WIDE = 2; // SSE2/NEON/wide f32x4
    public static final int SIMD_RUST_AVX2 = 3;  // x86_64 AVX2+FMA f32x8

    public static ByteBuffer allocateDirectLE(int capacityBytes) {
        return ByteBuffer.allocateDirect(capacityBytes).order(ByteOrder.LITTLE_ENDIAN);
    }

    public static int frameInBytes(int maxSources) {
        return FRAME_IN_HEADER_BYTES + maxSources * SOURCE_IN_STRIDE;
    }

    public static int frameOutBytes(int maxSources) {
        return FRAME_OUT_HEADER_BYTES + maxSources * SOURCE_OUT_STRIDE;
    }

    public static void writeBlockDelta(ByteBuffer buf, int index, int x, int y, int z, short packed) {
        int off = index * BLOCK_DELTA_STRIDE;
        buf.putInt(off, x);
        buf.putInt(off + 4, y);
        buf.putInt(off + 8, z);
        buf.putShort(off + 12, packed);
        buf.putShort(off + 14, (short) 0);
    }

    public static void writeSourceIn(ByteBuffer buf, int index, long sourceId,
                                     float x, float y, float z, float maxDist, int flags) {
        int off = FRAME_IN_HEADER_BYTES + index * SOURCE_IN_STRIDE;
        buf.putLong(off + SRC_IN_ID, sourceId);
        buf.putFloat(off + SRC_IN_X, x);
        buf.putFloat(off + SRC_IN_Y, y);
        buf.putFloat(off + SRC_IN_Z, z);
        buf.putFloat(off + SRC_IN_MAX_DIST, maxDist);
        buf.putInt(off + SRC_IN_FLAGS, flags);
        buf.putInt(off + SRC_IN_RESERVED, 0);
    }

    public static String simdTierName(int tier) {
        return switch (tier) {
            case SIMD_JAVA_FALLBACK -> "Java Fallback";
            case SIMD_RUST_SCALAR -> "Rust Scalar";
            case SIMD_RUST_4WIDE -> "Rust SIMD (4-wide)";
            case SIMD_RUST_AVX2 -> "Rust AVX2+FMA";
            default -> "Unknown(" + tier + ")";
        };
    }
}
