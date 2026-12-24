import com.redsmods.sound_physics_perfected.acoustic.core.AcousticProtocol;
import com.redsmods.sound_physics_perfected.acoustic.core.AcousticVoxel;
import com.redsmods.sound_physics_perfected.acoustic.nativebridge.NativeAcousticEngine;
import com.sun.management.ThreadMXBean;

import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;

public final class JniSmokeTest {
    public static void main(String[] args) {
        try (NativeAcousticEngine engine = new NativeAcousticEngine()) {
            System.out.println("Loaded Native Backend: " + engine.getBackendName() + " (tier=" + engine.getSimdTier() + ")");

            // Upload a stone section + block deltas
            ByteBuffer secBuf = AcousticProtocol.allocateDirectLE(AcousticProtocol.SECTION_VOXELS_BYTES);
            short stone = AcousticVoxel.pack(AcousticVoxel.MAT_STONE, AcousticVoxel.MAT_STONE, AcousticVoxel.SHAPE_FULL_CUBE, true, true, 0);
            short[] vox = new short[AcousticVoxel.SECTION_VOXEL_COUNT];
            for (int y = 0; y < 6; y++) {
                for (int z = 0; z < 16; z++) {
                    vox[AcousticVoxel.voxelIndex(4, y, z)] = stone;
                }
            }
            long mask = AcousticVoxel.computeMacroMask(vox);
            for (int i = 0; i < vox.length; i++) secBuf.putShort(i << 1, vox[i]);
            engine.uploadSection(0, 0, 0, mask, secBuf);

            ByteBuffer deltaBuf = AcousticProtocol.allocateDirectLE(AcousticProtocol.BLOCK_DELTA_STRIDE);
            AcousticProtocol.writeBlockDelta(deltaBuf, 0, 5, 2, 2, stone);
            engine.updateBlocksBatch(1, deltaBuf);

            ByteBuffer fin = AcousticProtocol.allocateDirectLE(AcousticProtocol.frameInBytes(4));
            ByteBuffer fout = AcousticProtocol.allocateDirectLE(AcousticProtocol.frameOutBytes(4));

            fin.putInt(AcousticProtocol.IN_ABI_VERSION, AcousticProtocol.ABI_VERSION);
            fin.putInt(AcousticProtocol.IN_SOURCE_COUNT, 1);
            fin.putLong(AcousticProtocol.IN_TICK_INDEX, 1L);
            fin.putFloat(AcousticProtocol.IN_LISTENER_X, 0.5f);
            fin.putFloat(AcousticProtocol.IN_LISTENER_Y, 2.5f);
            fin.putFloat(AcousticProtocol.IN_LISTENER_Z, 2.5f);
            fin.putInt(AcousticProtocol.IN_LISTENER_FLAGS, AcousticProtocol.LISTENER_FLAG_PERMEATION | AcousticProtocol.LISTENER_FLAG_REVERB);
            fin.putFloat(AcousticProtocol.IN_LOOK_Z, 1.0f);
            fin.putFloat(AcousticProtocol.IN_MAX_RAY_DIST, 64.0f);
            fin.putInt(AcousticProtocol.IN_RAYS_PER_TICK, 64);
            fin.putInt(AcousticProtocol.IN_MAX_BOUNCES, 4);
            fin.putFloat(AcousticProtocol.IN_BOUNCE_ENERGY_RETAIN, 0.9f);
            fin.putFloat(AcousticProtocol.IN_PERMEATION_ABSORPTION, 0.4f);
            fin.putFloat(AcousticProtocol.IN_MAX_BLOCKS_PERMEATED, 6.0f);
            fin.putFloat(AcousticProtocol.IN_EMA_ALPHA, 0.25f);
            fin.putFloat(AcousticProtocol.IN_CACHE_TTL_TICKS, 5.0f);
            fin.putFloat(AcousticProtocol.IN_LOCAL_PROBE_TTL_TICKS, 10.0f);
            fin.putFloat(AcousticProtocol.IN_GLOBAL_REVERB_INTENSITY, 2.0f);
            fin.putFloat(AcousticProtocol.IN_INDOOR_BIAS, 2.0f);
            fin.putFloat(AcousticProtocol.IN_OUTDOOR_BIAS, 0.2f);
            fin.putFloat(AcousticProtocol.IN_AIR_ABSORPTION_RATE, 0.003f);
            fin.putFloat(AcousticProtocol.IN_SOUND_SPEED, 343.0f);
            fin.putFloat(AcousticProtocol.IN_RT60_SABINE_CONSTANT, 0.161f);
            fin.putFloat(AcousticProtocol.IN_MAX_OVERALL_GAIN, 1.0f);
            fin.putFloat(AcousticProtocol.IN_SEND_FILTER_HF_REDUCTION, 0.7f);
            fin.putLong(AcousticProtocol.IN_RNG_SEED, 42L);
            fin.putFloat(AcousticProtocol.IN_DIRECTION_SLERP_RATE, 0.35f);
            AcousticProtocol.writeSourceIn(fin, 0, 1001L, 8.5f, 2.5f, 2.5f, 64.0f, 0);

            // Warmup
            for (int i = 0; i < 100; i++) {
                fin.putLong(AcousticProtocol.IN_TICK_INDEX, i + 1L);
                engine.tickFrame(fin, fout);
            }

            ThreadMXBean mx = (ThreadMXBean) ManagementFactory.getThreadMXBean();
            long tid = Thread.currentThread().threadId();
            long b0 = mx.getThreadAllocatedBytes(tid);
            for (int i = 0; i < 1000; i++) {
                fin.putLong(AcousticProtocol.IN_TICK_INDEX, 200L + i);
                engine.tickFrame(fin, fout);
            }
            long b1 = mx.getThreadAllocatedBytes(tid);

            int status = fout.getInt(AcousticProtocol.OUT_STATUS_CODE);
            int loaded = fout.getInt(AcousticProtocol.OUT_LOADED_SECTIONS);
            float directGain = fout.getFloat(AcousticProtocol.FRAME_OUT_HEADER_BYTES + AcousticProtocol.SRC_OUT_DIRECT_GAIN);
            float directGainHf = fout.getFloat(AcousticProtocol.FRAME_OUT_HEADER_BYTES + AcousticProtocol.SRC_OUT_DIRECT_GAIN_HF);
            float decayTime = fout.getFloat(AcousticProtocol.OUT_DECAY_TIME);
            int nanos = fout.getInt(AcousticProtocol.OUT_LAST_TICK_NANOS);

            System.out.printf("status=%d loaded=%d directGain=%.4f directGainHF=%.4f decay=%.3fs lastTick=%dus allocBytes(1000 ticks)=%d%n",
                    status, loaded, directGain, directGainHf, decayTime, nanos / 1000, (b1 - b0));
            if (status != AcousticProtocol.STATUS_OK || loaded != 1 || !(directGain > directGainHf) || (b1 - b0) != 0) {
                throw new AssertionError("JNI smoke verification failed!");
            }
            engine.unloadSection(0, 0, 0);
            engine.clearWorld();
            System.out.println("JNI SMOKE TEST PASSED (0 bytes allocated across 1000 ticks)!");
        }
    }
}
