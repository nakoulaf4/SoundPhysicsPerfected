package com.redsmods.sound_physics_perfected.acoustic.core;

import java.nio.ByteBuffer;

/**
 * Preallocated double-buffered snapshot published atomically by the audio-raytrace worker thread
 * and read lock-free by the client & OpenAL threads with 0 allocations.
 */
public final class AcousticFrameSnapshot {
    public volatile boolean valid = false;
    public long tickIndex;
    public int statusCode;
    public int processedSources;
    public int loadedSections;
    public int cacheHits;
    public int cacheMisses;
    public int simdTier;
    public int lastTickNanos;
    public String backendName = "Uninitialized";

    // Global OpenAL Soft EFX EAXReverb parameters
    public float decayTime = 0.5f;
    public float decayHfRatio = 0.7f;
    public float decayLfRatio = 0.85f;
    public float density = 0.5f;
    public float diffusion = 0.7f;
    public float gain = 0.0f;
    public float gainHf = 0.8f;
    public float gainLf = 0.9f;
    public float reflectionsGain = 0.0f;
    public float reflectionsDelay = 0.01f;
    public float lateReverbGain = 0.0f;
    public float lateReverbDelay = 0.02f;
    public float airAbsorptionGainHf = 0.99f;
    public float roomRolloffFactor = 0.0f;
    public float echoTime = 0.1f;
    public float echoDepth = 0.0f;
    public float modulationTime = 0.25f;
    public float modulationDepth = 0.0f;
    public float hfReference = 5000.0f;
    public float lfReference = 250.0f;
    public float skyRatio = 1.0f;
    public float meanFreePath = 16.0f;
    public float avgAbsorption = 0.2f;
    public float listenerEnclosure = 0.0f;

    // Dense per-source output arrays (preallocated for MAX_SOURCES = 512)
    public final long[] sourceIds = new long[AcousticProtocol.MAX_SOURCES];
    public final float[] directGain = new float[AcousticProtocol.MAX_SOURCES];
    public final float[] directGainHf = new float[AcousticProtocol.MAX_SOURCES];
    public final float[] reverbSendGain = new float[AcousticProtocol.MAX_SOURCES];
    public final float[] reverbSendGainHf = new float[AcousticProtocol.MAX_SOURCES];
    public final float[] virtualX = new float[AcousticProtocol.MAX_SOURCES];
    public final float[] virtualY = new float[AcousticProtocol.MAX_SOURCES];
    public final float[] virtualZ = new float[AcousticProtocol.MAX_SOURCES];
    public final float[] localEnclosure = new float[AcousticProtocol.MAX_SOURCES];

    public void readFrom(ByteBuffer out, long tickIndex, String backendName) {
        this.tickIndex = tickIndex;
        this.backendName = backendName;
        this.statusCode = out.getInt(AcousticProtocol.OUT_STATUS_CODE);
        int count = out.getInt(AcousticProtocol.OUT_PROCESSED_SOURCES);
        this.processedSources = Math.max(0, Math.min(count, AcousticProtocol.MAX_SOURCES));
        this.loadedSections = out.getInt(AcousticProtocol.OUT_LOADED_SECTIONS);
        this.cacheHits = out.getInt(AcousticProtocol.OUT_CACHE_HITS);
        this.cacheMisses = out.getInt(AcousticProtocol.OUT_CACHE_MISSES);
        this.simdTier = out.getInt(AcousticProtocol.OUT_SIMD_TIER);
        this.lastTickNanos = out.getInt(AcousticProtocol.OUT_LAST_TICK_NANOS);

        this.decayTime = out.getFloat(AcousticProtocol.OUT_DECAY_TIME);
        this.decayHfRatio = out.getFloat(AcousticProtocol.OUT_DECAY_HF_RATIO);
        this.decayLfRatio = out.getFloat(AcousticProtocol.OUT_DECAY_LF_RATIO);
        this.density = out.getFloat(AcousticProtocol.OUT_DENSITY);
        this.diffusion = out.getFloat(AcousticProtocol.OUT_DIFFUSION);
        this.gain = out.getFloat(AcousticProtocol.OUT_GAIN);
        this.gainHf = out.getFloat(AcousticProtocol.OUT_GAIN_HF);
        this.gainLf = out.getFloat(AcousticProtocol.OUT_GAIN_LF);
        this.reflectionsGain = out.getFloat(AcousticProtocol.OUT_REFLECTIONS_GAIN);
        this.reflectionsDelay = out.getFloat(AcousticProtocol.OUT_REFLECTIONS_DELAY);
        this.lateReverbGain = out.getFloat(AcousticProtocol.OUT_LATE_REVERB_GAIN);
        this.lateReverbDelay = out.getFloat(AcousticProtocol.OUT_LATE_REVERB_DELAY);
        this.airAbsorptionGainHf = out.getFloat(AcousticProtocol.OUT_AIR_ABSORPTION_GAIN_HF);
        this.roomRolloffFactor = out.getFloat(AcousticProtocol.OUT_ROOM_ROLLOFF_FACTOR);
        this.echoTime = out.getFloat(AcousticProtocol.OUT_ECHO_TIME);
        this.echoDepth = out.getFloat(AcousticProtocol.OUT_ECHO_DEPTH);
        this.modulationTime = out.getFloat(AcousticProtocol.OUT_MODULATION_TIME);
        this.modulationDepth = out.getFloat(AcousticProtocol.OUT_MODULATION_DEPTH);
        this.hfReference = out.getFloat(AcousticProtocol.OUT_HF_REFERENCE);
        this.lfReference = out.getFloat(AcousticProtocol.OUT_LF_REFERENCE);
        this.skyRatio = out.getFloat(AcousticProtocol.OUT_SKY_RATIO);
        this.meanFreePath = out.getFloat(AcousticProtocol.OUT_MEAN_FREE_PATH);
        this.avgAbsorption = out.getFloat(AcousticProtocol.OUT_AVG_ABSORPTION);
        this.listenerEnclosure = out.getFloat(AcousticProtocol.OUT_LISTENER_ENCLOSURE);

        for (int i = 0; i < processedSources; i++) {
            int base = AcousticProtocol.FRAME_OUT_HEADER_BYTES + i * AcousticProtocol.SOURCE_OUT_STRIDE;
            sourceIds[i] = out.getLong(base + AcousticProtocol.SRC_OUT_ID);
            directGain[i] = out.getFloat(base + AcousticProtocol.SRC_OUT_DIRECT_GAIN);
            directGainHf[i] = out.getFloat(base + AcousticProtocol.SRC_OUT_DIRECT_GAIN_HF);
            reverbSendGain[i] = out.getFloat(base + AcousticProtocol.SRC_OUT_REVERB_SEND_GAIN);
            reverbSendGainHf[i] = out.getFloat(base + AcousticProtocol.SRC_OUT_REVERB_SEND_HF);
            virtualX[i] = out.getFloat(base + AcousticProtocol.SRC_OUT_VIRTUAL_X);
            virtualY[i] = out.getFloat(base + AcousticProtocol.SRC_OUT_VIRTUAL_Y);
            virtualZ[i] = out.getFloat(base + AcousticProtocol.SRC_OUT_VIRTUAL_Z);
            localEnclosure[i] = out.getFloat(base + AcousticProtocol.SRC_OUT_LOCAL_ENCLOSURE);
        }
        this.valid = (statusCode == AcousticProtocol.STATUS_OK);
    }

    public int findSourceIndex(long sourceId) {
        int n = processedSources;
        for (int i = 0; i < n; i++) {
            if (sourceIds[i] == sourceId) {
                return i;
            }
        }
        return -1;
    }

    public float cacheHitRatePercent() {
        int total = cacheHits + cacheMisses;
        return total > 0 ? (100.0f * cacheHits / total) : 100.0f;
    }
}
