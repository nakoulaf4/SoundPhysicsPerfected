package com.redsmods.sound_physics_perfected.acoustic.core;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Pure-Java 17/21 zero-allocation fallback engine implementing the exact same mathematics,
 * 16x16x16 toroidal section grid, 2-level hierarchical analytic 3D DDA, QMC R2 Fibonacci sampling,
 * 2x2x2 spatial source cache, 4x4x4 local enclosure probe, stabilized diffraction directionality,
 * and OpenAL EFX EAXReverb formulas as the Rust `spp-native` core.
 *
 * All working SoA arrays and cache tables are preallocated once in the constructor so hot-loop
 * {@link #tickFrame(ByteBuffer, ByteBuffer)} performs 0 heap allocations.
 */
public final class JavaAcousticEngine implements AcousticEngine {
    private static final float EPS_STEP = 1.0e-4f;
    private static final int MAX_DDA_STEPS = 512;
    private static final float THIN_PANE_FACTOR = 0.35f;
    private static final float PARTIAL_BLOCK_FACTOR = 0.55f;

    private static final double R2_A1 = 0.754_877_666_246_692_7;
    private static final double R2_A2 = 0.569_840_290_998_053_2;
    private static final double GOLDEN_RATIO = (1.0 + Math.sqrt(5.0)) * 0.5;

    private static final int SOURCE_CACHE_SLOTS = 512;
    private static final int LOCAL_PROBE_SLOTS = 256;
    private static final int DIR_STATE_SLOTS = 512;

    private static final float[] PROBE_DX = {1f, -1f, 0f, 0f, 0f, 0f, 0.577_350_26f, -0.577_350_26f};
    private static final float[] PROBE_DY = {0f, 0f, 1f, -1f, 0f, 0f, 0.577_350_26f, 0.577_350_26f};
    private static final float[] PROBE_DZ = {0f, 0f, 0f, 0f, 1f, -1f, 0.577_350_26f, -0.577_350_26f};

    private final ToroidalSectionGrid grid = new ToroidalSectionGrid();
    private final float[] absBb = new float[AcousticVoxel.MATERIAL_COUNT];
    private final float[] absHf = new float[AcousticVoxel.MATERIAL_COUNT];
    private final float[] reflBb = new float[AcousticVoxel.MATERIAL_COUNT];
    private final float[] reflHf = new float[AcousticVoxel.MATERIAL_COUNT];

    // EMA state
    private boolean emaInitialized = false;
    private float emaMeanFreePath = 12.0f;
    private float emaSkyRatio = 1.0f;
    private float emaAvgAbsorption = 0.2f;
    private float emaEarlyRatio = 0.0f;
    private float emaLateStrength = 0.0f;
    private float emaLastLx = 0.0f;
    private float emaLastLy = 0.0f;
    private float emaLastLz = 0.0f;

    // Preallocated 4-ray listener bundle SoA buffers
    private final float[] bOx = new float[4];
    private final float[] bOy = new float[4];
    private final float[] bOz = new float[4];
    private final float[] bDx = new float[4];
    private final float[] bDy = new float[4];
    private final float[] bDz = new float[4];
    private final float[] bEnergy = new float[4];
    private final float[] bTotalDist = new float[4];
    private final float[] bNx = new float[4];
    private final float[] bNy = new float[4];
    private final float[] bNz = new float[4];
    private final float[] bHx = new float[4];
    private final float[] bHy = new float[4];
    private final float[] bHz = new float[4];

    // Scratch room metrics sample
    private float smpPathDistSum;
    private int smpPathCount;
    private int smpHitCount;
    private int smpSkyCount;
    private float smpAbsorptionSum;
    private float smpAbsorptionWeightSum;
    private float smpEarlyEnergy;
    private float smpLateEnergy;

    // Scratch EAXReverb output fields
    private float revDecayTime, revDecayHfRatio, revDecayLfRatio, revDensity, revDiffusion;
    private float revGain, revGainHf, revGainLf, revReflectionsGain, revReflectionsDelay;
    private float revLateReverbGain, revLateReverbDelay, revAirAbsorptionGainHf, revRoomRolloffFactor;
    private float revEchoTime, revEchoDepth, revModulationTime, revModulationDepth;
    private float revHfReference, revLfReference, revSkyRatio, revMeanFreePath, revAvgAbsorption, revListenerEnclosure;

    // Scratch DDA result registers (zero object allocations)
    private float permAccBb, permAccHf;
    private boolean hitFound;
    private float hitDist, hitX, hitY, hitZ, hitNx, hitNy, hitNz, hitReflBb;
    private float aabbEnter, aabbExit, aabbNx, aabbNy, aabbNz;
    private float boxExitT, boxExitNx, boxExitNy, boxExitNz;
    private float qmcDirX, qmcDirY, qmcDirZ;
    private float diffDirX, diffDirY, diffDirZ;
    private float smoothDirX, smoothDirY, smoothDirZ;
    private float sendRevGain, sendRevGainHf;

    // Preallocated 2x2x2 spatial source cache (SoA)
    private final boolean[] scOccupied = new boolean[SOURCE_CACHE_SLOTS];
    private final int[] scQx = new int[SOURCE_CACHE_SLOTS];
    private final int[] scQy = new int[SOURCE_CACHE_SLOTS];
    private final int[] scQz = new int[SOURCE_CACHE_SLOTS];
    private final long[] scEpoch = new long[SOURCE_CACHE_SLOTS];
    private final long[] scTick = new long[SOURCE_CACHE_SLOTS];
    private final float[] scLx = new float[SOURCE_CACHE_SLOTS];
    private final float[] scLy = new float[SOURCE_CACHE_SLOTS];
    private final float[] scLz = new float[SOURCE_CACHE_SLOTS];
    private final float[] scDirectGain = new float[SOURCE_CACHE_SLOTS];
    private final float[] scDirectGainHf = new float[SOURCE_CACHE_SLOTS];
    private final float[] scDirX = new float[SOURCE_CACHE_SLOTS];
    private final float[] scDirY = new float[SOURCE_CACHE_SLOTS];
    private final float[] scDirZ = new float[SOURCE_CACHE_SLOTS];

    // Preallocated 4x4x4 local enclosure probe cache (SoA)
    private final boolean[] lpOccupied = new boolean[LOCAL_PROBE_SLOTS];
    private final int[] lpCx = new int[LOCAL_PROBE_SLOTS];
    private final int[] lpCy = new int[LOCAL_PROBE_SLOTS];
    private final int[] lpCz = new int[LOCAL_PROBE_SLOTS];
    private final long[] lpEpoch = new long[LOCAL_PROBE_SLOTS];
    private final long[] lpTick = new long[LOCAL_PROBE_SLOTS];
    private final float[] lpEnclosure = new float[LOCAL_PROBE_SLOTS];

    // Preallocated per-source slerp direction state (SoA)
    private final boolean[] dsOccupied = new boolean[DIR_STATE_SLOTS];
    private final long[] dsSourceId = new long[DIR_STATE_SLOTS];
    private final long[] dsLastTick = new long[DIR_STATE_SLOTS];
    private final float[] dsDirX = new float[DIR_STATE_SLOTS];
    private final float[] dsDirY = new float[DIR_STATE_SLOTS];
    private final float[] dsDirZ = new float[DIR_STATE_SLOTS];

    // Preallocated per-frame source scratch (SoA, MAX_SOURCES = 512)
    private final long[] outId = new long[AcousticProtocol.MAX_SOURCES];
    private final float[] outDirectGain = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] outDirectGainHf = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] outReverbGain = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] outReverbGainHf = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] outVirtX = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] outVirtY = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] outVirtZ = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] outLocalEnc = new float[AcousticProtocol.MAX_SOURCES];

    private final int[] missIdx = new int[AcousticProtocol.MAX_SOURCES];
    private final long[] missId = new long[AcousticProtocol.MAX_SOURCES];
    private final float[] missX = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] missY = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] missZ = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] missMaxDist = new float[AcousticProtocol.MAX_SOURCES];
    private final int[] missFlags = new int[AcousticProtocol.MAX_SOURCES];

    private final int[] cellRepSlot = new int[SOURCE_CACHE_SLOTS];
    private final int[] dupOf = new int[AcousticProtocol.MAX_SOURCES];
    private final float[] uniqueX = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] uniqueY = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] uniqueZ = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] uniqueMaxDist = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] uniqueGainBb = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] uniqueGainHf = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] uniqueDirX = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] uniqueDirY = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] uniqueDirZ = new float[AcousticProtocol.MAX_SOURCES];

    // Reusable 4-portal scratch for diffraction
    private final float[] portalX = new float[4];
    private final float[] portalY = new float[4];
    private final float[] portalZ = new float[4];

    public JavaAcousticEngine() {
        this(null);
    }

    public JavaAcousticEngine(ByteBuffer materialLutBuf) {
        System.arraycopy(AcousticVoxel.DEFAULT_ABSORPTION_BROADBAND, 0, absBb, 0, AcousticVoxel.MATERIAL_COUNT);
        System.arraycopy(AcousticVoxel.DEFAULT_ABSORPTION_HF, 0, absHf, 0, AcousticVoxel.MATERIAL_COUNT);
        System.arraycopy(AcousticVoxel.DEFAULT_REFLECTIVITY_BROADBAND, 0, reflBb, 0, AcousticVoxel.MATERIAL_COUNT);
        System.arraycopy(AcousticVoxel.DEFAULT_REFLECTIVITY_HF, 0, reflHf, 0, AcousticVoxel.MATERIAL_COUNT);

        if (materialLutBuf != null && materialLutBuf.capacity() >= AcousticProtocol.MATERIAL_LUT_BYTES) {
            for (int i = 0; i < AcousticVoxel.MATERIAL_COUNT; i++) {
                absBb[i] = sanitizeNonNeg(materialLutBuf.getFloat(i * 4), absBb[i], 20.0f);
                absHf[i] = sanitizeNonNeg(materialLutBuf.getFloat(64 + i * 4), absHf[i], 30.0f);
                reflBb[i] = sanitizeNonNeg(materialLutBuf.getFloat(128 + i * 4), reflBb[i], 1.0f);
                reflHf[i] = sanitizeNonNeg(materialLutBuf.getFloat(192 + i * 4), reflHf[i], 1.0f);
            }
        }
    }

    private static float sanitizeNonNeg(float v, float fallback, float maxVal) {
        return Float.isFinite(v) ? clamp(v, 0.0f, maxVal) : fallback;
    }

    private static float clamp(float v, float min, float max) {
        return v < min ? min : (v > max ? max : v);
    }

    private static double clampD(double v, double min, double max) {
        return v < min ? min : (v > max ? max : v);
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static int floorClampedI32(float v) {
        if (!Float.isFinite(v)) return 0;
        double f = Math.floor(v);
        if (f < -30_000_000.0) return -30_000_000;
        if (f > 30_000_000.0) return 30_000_000;
        return (int) f;
    }

    private static float safeInv(float d) {
        return Math.abs(d) > 1.0e-8f ? (1.0f / d) : Float.POSITIVE_INFINITY;
    }

    private static int hashCoords(int x, int y, int z, int mask) {
        int h = (x * 0x9E3779B1) ^ (y * 0x85EBCA77) ^ (z * 0xC2B2AE3D);
        h ^= (h >>> 16);
        return h & mask;
    }

    private static int hashU64(long v, int mask) {
        long h = v * 0x9E3779B97F4A7C15L;
        h ^= (h >>> 33);
        return ((int) h) & mask;
    }

    @Override
    public void uploadSection(int sx, int sy, int sz, long macroMask, ByteBuffer voxels4096) {
        grid.uploadSection(sx, sy, sz, macroMask, voxels4096);
    }

    @Override
    public void uploadSectionsBatch(int count, ByteBuffer sectionsBatchBuf) {
        if (count <= 0 || sectionsBatchBuf == null) return;
        if (sectionsBatchBuf.capacity() < count * AcousticProtocol.SECTION_BATCH_STRIDE) return;
        grid.uploadSectionsBatch(count, sectionsBatchBuf);
    }

    @Override
    public void unloadSection(int sx, int sy, int sz) {
        grid.unloadSection(sx, sy, sz);
    }

    @Override
    public void updateBlocksBatch(int count, ByteBuffer blockDeltasBuf) {
        if (count <= 0 || blockDeltasBuf == null) return;
        if (blockDeltasBuf.capacity() < count * AcousticProtocol.BLOCK_DELTA_STRIDE) return;
        grid.updateBlocksBatch(count, blockDeltasBuf);
    }

    @Override
    public void clearWorld() {
        grid.clear();
        emaInitialized = false;
        emaMeanFreePath = 12.0f;
        emaSkyRatio = 1.0f;
        emaAvgAbsorption = 0.2f;
        emaEarlyRatio = 0.0f;
        emaLateStrength = 0.0f;
        emaLastLx = 0.0f;
        emaLastLy = 0.0f;
        emaLastLz = 0.0f;
        Arrays.fill(scOccupied, false);
        Arrays.fill(lpOccupied, false);
        Arrays.fill(dsOccupied, false);
    }

    @Override
    public void tickFrame(ByteBuffer in, ByteBuffer out) {
        long tStart = System.nanoTime();
        if (out == null || out.capacity() < AcousticProtocol.FRAME_OUT_HEADER_BYTES) {
            return;
        }
        if (in == null || in.capacity() < AcousticProtocol.FRAME_IN_HEADER_BYTES) {
            resetReverbScratch();
            writeOutHeader(out, AcousticProtocol.STATUS_ERR_BUFFER_TOO_SMALL, 0, 0, 0, 0);
            return;
        }
        int abi = in.getInt(AcousticProtocol.IN_ABI_VERSION);
        if (abi != AcousticProtocol.ABI_VERSION) {
            resetReverbScratch();
            writeOutHeader(out, AcousticProtocol.STATUS_ERR_ABI_MISMATCH, 0, 0, 0, 0);
            return;
        }

        int rawCount = in.getInt(AcousticProtocol.IN_SOURCE_COUNT);
        int sourceCount = rawCount < 0 ? 0 : Math.min(rawCount, AcousticProtocol.MAX_SOURCES);
        int reqIn = AcousticProtocol.FRAME_IN_HEADER_BYTES + sourceCount * AcousticProtocol.SOURCE_IN_STRIDE;
        int reqOut = AcousticProtocol.FRAME_OUT_HEADER_BYTES + sourceCount * AcousticProtocol.SOURCE_OUT_STRIDE;
        if (in.capacity() < reqIn || out.capacity() < reqOut) {
            resetReverbScratch();
            writeOutHeader(out, AcousticProtocol.STATUS_ERR_BUFFER_TOO_SMALL, 0, 0, 0, 0);
            return;
        }

        long tickIndex = in.getLong(AcousticProtocol.IN_TICK_INDEX);
        float lx = in.getFloat(AcousticProtocol.IN_LISTENER_X);
        float ly = in.getFloat(AcousticProtocol.IN_LISTENER_Y);
        float lz = in.getFloat(AcousticProtocol.IN_LISTENER_Z);
        if (!Float.isFinite(lx) || !Float.isFinite(ly) || !Float.isFinite(lz)) {
            resetReverbScratch();
            writeOutHeader(out, AcousticProtocol.STATUS_ERR_INVALID_INPUT, 0, 0, 0, 0);
            return;
        }

        int listenerFlags = in.getInt(AcousticProtocol.IN_LISTENER_FLAGS);
        float maxRayDist = in.getFloat(AcousticProtocol.IN_MAX_RAY_DIST);
        int raysPerTick = in.getInt(AcousticProtocol.IN_RAYS_PER_TICK);
        int maxBounces = in.getInt(AcousticProtocol.IN_MAX_BOUNCES);
        float bounceRetain = in.getFloat(AcousticProtocol.IN_BOUNCE_ENERGY_RETAIN);
        float permBase = clamp(in.getFloat(AcousticProtocol.IN_PERMEATION_ABSORPTION), 0.01f, 0.99f);
        float maxBlocksPerm = clamp(in.getFloat(AcousticProtocol.IN_MAX_BLOCKS_PERMEATED), 0.5f, 32.0f);
        float emaAlpha = in.getFloat(AcousticProtocol.IN_EMA_ALPHA);
        long ttlTicks = (long) Math.max(0.0f, in.getFloat(AcousticProtocol.IN_CACHE_TTL_TICKS));
        long localTtlTicks = (long) Math.max(0.0f, in.getFloat(AcousticProtocol.IN_LOCAL_PROBE_TTL_TICKS));
        float globalReverbIntensity = in.getFloat(AcousticProtocol.IN_GLOBAL_REVERB_INTENSITY);
        float indoorBias = in.getFloat(AcousticProtocol.IN_INDOOR_BIAS);
        float outdoorBias = in.getFloat(AcousticProtocol.IN_OUTDOOR_BIAS);
        float airAbsorptionRate = in.getFloat(AcousticProtocol.IN_AIR_ABSORPTION_RATE);
        float soundSpeed = in.getFloat(AcousticProtocol.IN_SOUND_SPEED);
        float rt60Sabine = in.getFloat(AcousticProtocol.IN_RT60_SABINE_CONSTANT);
        float maxOverallGain = in.getFloat(AcousticProtocol.IN_MAX_OVERALL_GAIN);
        float sendHfReduction = in.getFloat(AcousticProtocol.IN_SEND_FILTER_HF_REDUCTION);
        long rngSeed = in.getLong(AcousticProtocol.IN_RNG_SEED);
        float slerpRate = clamp(in.getFloat(AcousticProtocol.IN_DIRECTION_SLERP_RATE), 0.05f, 1.0f);
        int reservedFlags = in.getInt(AcousticProtocol.IN_RESERVED_FLAGS);

        // 1. Listener QMC ray bounce pass -> EAXReverb
        computeListenerReverb(
                tickIndex, lx, ly, lz, listenerFlags, maxRayDist, raysPerTick, maxBounces,
                bounceRetain, emaAlpha, globalReverbIntensity, indoorBias, outdoorBias,
                airAbsorptionRate, soundSpeed, rt60Sabine, maxOverallGain, rngSeed, reservedFlags
        );

        // 2. Per-source permeation, 2x2x2 spatial cache, 4x4x4 local probe, diffraction & slerp
        boolean permeationEnabled = (listenerFlags & AcousticProtocol.LISTENER_FLAG_PERMEATION) != 0;
        boolean cacheDisabled = (reservedFlags & AcousticProtocol.ENGINE_FLAG_DISABLE_CACHE) != 0;
        long worldEpoch = grid.getWorldEpoch();
        int cacheHits = 0;
        int cacheMisses = 0;
        int missCount = 0;

        for (int idx = 0; idx < sourceCount; idx++) {
            int off = AcousticProtocol.FRAME_IN_HEADER_BYTES + idx * AcousticProtocol.SOURCE_IN_STRIDE;
            long sid = in.getLong(off + AcousticProtocol.SRC_IN_ID);
            float sx = in.getFloat(off + AcousticProtocol.SRC_IN_X);
            float sy = in.getFloat(off + AcousticProtocol.SRC_IN_Y);
            float sz = in.getFloat(off + AcousticProtocol.SRC_IN_Z);
            float rawMaxDist = in.getFloat(off + AcousticProtocol.SRC_IN_MAX_DIST);
            int sFlags = in.getInt(off + AcousticProtocol.SRC_IN_FLAGS);

            if (!Float.isFinite(sx) || !Float.isFinite(sy) || !Float.isFinite(sz)) {
                outId[idx] = sid;
                outDirectGain[idx] = 0.0f;
                outDirectGainHf[idx] = 0.0f;
                outReverbGain[idx] = 0.0f;
                outReverbGainHf[idx] = 0.0f;
                outVirtX[idx] = lx;
                outVirtY[idx] = ly;
                outVirtZ[idx] = lz;
                outLocalEnc[idx] = 0.0f;
                continue;
            }

            float dx = sx - lx;
            float dy = sy - ly;
            float dz = sz - lz;
            float dist = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            float maxDist = (Float.isFinite(rawMaxDist) && rawMaxDist > 0.0f) ? rawMaxDist : 64.0f;

            if (dist > maxDist * 1.15f) {
                outId[idx] = sid;
                outDirectGain[idx] = 0.0f;
                outDirectGainHf[idx] = 0.0f;
                outReverbGain[idx] = 0.0f;
                outReverbGainHf[idx] = 0.0f;
                outVirtX[idx] = sx;
                outVirtY[idx] = sy;
                outVirtZ[idx] = sz;
                outLocalEnc[idx] = revListenerEnclosure;
                continue;
            }

            if (!permeationEnabled) {
                float localEnc = getOrProbeLocalEnclosure(
                        sx, sy, sz, sFlags, dist, maxDist, tickIndex, localTtlTicks, worldEpoch,
                        revListenerEnclosure, cacheDisabled);
                computeHybridReverbSend(maxOverallGain, sendHfReduction, localEnc, 1.0f);
                outId[idx] = sid;
                outDirectGain[idx] = 1.0f;
                outDirectGainHf[idx] = 1.0f;
                outReverbGain[idx] = sendRevGain;
                outReverbGainHf[idx] = sendRevGainHf;
                outVirtX[idx] = sx;
                outVirtY[idx] = sy;
                outVirtZ[idx] = sz;
                outLocalEnc[idx] = localEnc;
                continue;
            }

            int qx = floorClampedI32(sx) >> 1;
            int qy = floorClampedI32(sy) >> 1;
            int qz = floorClampedI32(sz) >> 1;
            boolean forceRefresh = (sFlags & AcousticProtocol.SRC_FLAG_FORCE_REFRESH) != 0;

            if (!cacheDisabled && !forceRefresh) {
                int slot = lookupSourceCache(qx, qy, qz, worldEpoch, tickIndex, ttlTicks, lx, ly, lz);
                if (slot >= 0) {
                    cacheHits++;
                    float localEnc = getOrProbeLocalEnclosure(
                            sx, sy, sz, sFlags, dist, maxDist, tickIndex, localTtlTicks, worldEpoch,
                            revListenerEnclosure, false);
                    smoothDirection(sid, tickIndex, scDirX[slot], scDirY[slot], scDirZ[slot], slerpRate);
                    computeHybridReverbSend(maxOverallGain, sendHfReduction, localEnc, scDirectGain[slot]);
                    outId[idx] = sid;
                    outDirectGain[idx] = scDirectGain[slot];
                    outDirectGainHf[idx] = scDirectGainHf[slot];
                    outReverbGain[idx] = sendRevGain;
                    outReverbGainHf[idx] = sendRevGainHf;
                    outVirtX[idx] = lx + smoothDirX * dist;
                    outVirtY[idx] = ly + smoothDirY * dist;
                    outVirtZ[idx] = lz + smoothDirZ * dist;
                    outLocalEnc[idx] = localEnc;
                    continue;
                }
            }

            outLocalEnc[idx] = dist; // stash distance for miss pass
            missIdx[missCount] = idx;
            missId[missCount] = sid;
            missX[missCount] = sx;
            missY[missCount] = sy;
            missZ[missCount] = sz;
            missMaxDist[missCount] = maxDist;
            missFlags[missCount] = sFlags;
            missCount++;
        }

        // Intra-frame 2x2x2 deduplication of cache misses
        int uniqueCount = 0;
        Arrays.fill(cellRepSlot, -1);

        for (int m = 0; m < missCount; m++) {
            float sx = missX[m];
            float sy = missY[m];
            float sz = missZ[m];
            int qx = floorClampedI32(sx) >> 1;
            int qy = floorClampedI32(sy) >> 1;
            int qz = floorClampedI32(sz) >> 1;
            boolean forceRefresh = (missFlags[m] & AcousticProtocol.SRC_FLAG_FORCE_REFRESH) != 0;
            int h = hashCoords(qx, qy, qz, SOURCE_CACHE_SLOTS - 1);

            if (!cacheDisabled && !forceRefresh && cellRepSlot[h] >= 0) {
                int repU = cellRepSlot[h];
                if ((floorClampedI32(uniqueX[repU]) >> 1) == qx
                        && (floorClampedI32(uniqueY[repU]) >> 1) == qy
                        && (floorClampedI32(uniqueZ[repU]) >> 1) == qz) {
                    dupOf[m] = repU;
                    cacheHits++;
                    continue;
                }
            }
            int uIdx = uniqueCount++;
            uniqueX[uIdx] = sx;
            uniqueY[uIdx] = sy;
            uniqueZ[uIdx] = sz;
            uniqueMaxDist[uIdx] = missMaxDist[m];
            dupOf[m] = uIdx;
            if (!cacheDisabled && !forceRefresh) {
                cellRepSlot[h] = uIdx;
            }
            cacheMisses++;
        }

        // Trace unique misses
        float lnBase = (float) Math.log(clamp(permBase, 1.0e-4f, 1.0f));
        for (int u = 0; u < uniqueCount; u++) {
            float sx = uniqueX[u];
            float sy = uniqueY[u];
            float sz = uniqueZ[u];
            float dx = sx - lx;
            float dy = sy - ly;
            float dz = sz - lz;
            float dist = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            float gbb = 1.0f;
            float ghf = 1.0f;
            if (dist > 1.0e-5f) {
                float invD = 1.0f / dist;
                tracePermeationRay(lx, ly, lz, dx * invD, dy * invD, dz * invD, dist, maxBlocksPerm);
                gbb = clamp((float) Math.exp(permAccBb * lnBase), 0.0f, 1.0f);
                ghf = clamp((float) Math.exp(permAccHf * lnBase), 0.0f, 1.0f);
            }
            uniqueGainBb[u] = gbb;
            uniqueGainHf[u] = ghf;
            computeDiffractionDirection(lx, ly, lz, sx, sy, sz, uniqueMaxDist[u], dist, gbb, maxBlocksPerm, permBase);
            uniqueDirX[u] = diffDirX;
            uniqueDirY[u] = diffDirY;
            uniqueDirZ[u] = diffDirZ;
        }

        // Populate 2x2x2 cache
        if (!cacheDisabled) {
            for (int u = 0; u < uniqueCount; u++) {
                int qx = floorClampedI32(uniqueX[u]) >> 1;
                int qy = floorClampedI32(uniqueY[u]) >> 1;
                int qz = floorClampedI32(uniqueZ[u]) >> 1;
                int slot = hashCoords(qx, qy, qz, SOURCE_CACHE_SLOTS - 1);
                scOccupied[slot] = true;
                scQx[slot] = qx;
                scQy[slot] = qy;
                scQz[slot] = qz;
                scEpoch[slot] = worldEpoch;
                scTick[slot] = tickIndex;
                scLx[slot] = lx;
                scLy[slot] = ly;
                scLz[slot] = lz;
                scDirectGain[slot] = uniqueGainBb[u];
                scDirectGainHf[slot] = uniqueGainHf[u];
                scDirX[slot] = uniqueDirX[u];
                scDirY[slot] = uniqueDirY[u];
                scDirZ[slot] = uniqueDirZ[u];
            }
        }

        // Finalize miss & intra-frame dedup outputs
        for (int m = 0; m < missCount; m++) {
            int outI = missIdx[m];
            int repU = dupOf[m];
            float dist = outLocalEnc[outI];
            float gbb = uniqueGainBb[repU];
            float ghf = uniqueGainHf[repU];

            float localEnc = getOrProbeLocalEnclosure(
                    missX[m], missY[m], missZ[m], missFlags[m], dist, missMaxDist[m],
                    tickIndex, localTtlTicks, worldEpoch, revListenerEnclosure, cacheDisabled);
            smoothDirection(missId[m], tickIndex, uniqueDirX[repU], uniqueDirY[repU], uniqueDirZ[repU], slerpRate);
            computeHybridReverbSend(maxOverallGain, sendHfReduction, localEnc, gbb);

            outId[outI] = missId[m];
            outDirectGain[outI] = gbb;
            outDirectGainHf[outI] = ghf;
            outReverbGain[outI] = sendRevGain;
            outReverbGainHf[outI] = sendRevGainHf;
            outVirtX[outI] = lx + smoothDirX * dist;
            outVirtY[outI] = ly + smoothDirY * dist;
            outVirtZ[outI] = lz + smoothDirZ * dist;
            outLocalEnc[outI] = localEnc;
        }

        long elapsed = System.nanoTime() - tStart;
        int elapsedNs = (int) Math.min(elapsed, Integer.MAX_VALUE);
        writeOutHeader(out, AcousticProtocol.STATUS_OK, sourceCount, cacheHits, cacheMisses, elapsedNs);

        for (int idx = 0; idx < sourceCount; idx++) {
            int off = AcousticProtocol.FRAME_OUT_HEADER_BYTES + idx * AcousticProtocol.SOURCE_OUT_STRIDE;
            out.putLong(off + AcousticProtocol.SRC_OUT_ID, outId[idx]);
            out.putFloat(off + AcousticProtocol.SRC_OUT_DIRECT_GAIN, outDirectGain[idx]);
            out.putFloat(off + AcousticProtocol.SRC_OUT_DIRECT_GAIN_HF, outDirectGainHf[idx]);
            out.putFloat(off + AcousticProtocol.SRC_OUT_REVERB_SEND_GAIN, outReverbGain[idx]);
            out.putFloat(off + AcousticProtocol.SRC_OUT_REVERB_SEND_HF, outReverbGainHf[idx]);
            out.putFloat(off + AcousticProtocol.SRC_OUT_VIRTUAL_X, outVirtX[idx]);
            out.putFloat(off + AcousticProtocol.SRC_OUT_VIRTUAL_Y, outVirtY[idx]);
            out.putFloat(off + AcousticProtocol.SRC_OUT_VIRTUAL_Z, outVirtZ[idx]);
            out.putFloat(off + AcousticProtocol.SRC_OUT_LOCAL_ENCLOSURE, outLocalEnc[idx]);
        }
    }

    private void computeListenerReverb(
            long tickIndex, float lx, float ly, float lz, int listenerFlags,
            float rawMaxRayDist, int rawRaysPerTick, int rawMaxBounces,
            float rawBounceRetain, float emaAlpha, float globalReverbIntensity,
            float indoorBias, float outdoorBias, float airAbsorptionRate,
            float rawSoundSpeed, float rt60Sabine, float maxOverallGain,
            long rngSeed, int reservedFlags) {

        boolean reverbEnabled = (listenerFlags & AcousticProtocol.LISTENER_FLAG_REVERB) != 0;
        if (!reverbEnabled) {
            resetReverbScratch();
            return;
        }
        boolean resetEma = (listenerFlags & AcousticProtocol.LISTENER_FLAG_RESET_EMA) != 0;
        boolean disableAmort = (reservedFlags & AcousticProtocol.ENGINE_FLAG_DISABLE_AMORTIZATION) != 0;

        int raysPerTick = Math.max(4, Math.min(2048, rawRaysPerTick));
        float maxRayDist = clamp(rawMaxRayDist, 8.0f, 256.0f);
        int maxBounces = Math.max(0, Math.min(16, rawMaxBounces));
        float bounceRetain = clamp(rawBounceRetain, 0.1f, 0.99f);
        float soundSpeed = clamp(rawSoundSpeed, 100.0f, 1500.0f);
        float earlyDistCutoff = 0.05f * soundSpeed;

        smpPathDistSum = 0.0f;
        smpPathCount = 0;
        smpHitCount = 0;
        smpSkyCount = 0;
        smpAbsorptionSum = 0.0f;
        smpAbsorptionWeightSum = 0.0f;
        smpEarlyEnergy = 0.0f;
        smpLateEnergy = 0.0f;

        for (int i = 0; i < raysPerTick; i += 4) {
            int activeMask = 0;
            for (int lane = 0; lane < 4; lane++) {
                if (i + lane < raysPerTick) {
                    qmcFibonacciDirection(i + lane, raysPerTick, tickIndex, rngSeed);
                    bOx[lane] = lx;
                    bOy[lane] = ly;
                    bOz[lane] = lz;
                    bDx[lane] = qmcDirX;
                    bDy[lane] = qmcDirY;
                    bDz[lane] = qmcDirZ;
                    bEnergy[lane] = 1.0f;
                    bTotalDist[lane] = 0.0f;
                    activeMask |= (1 << lane);
                }
            }

            for (int bounce = 0; bounce <= maxBounces && activeMask != 0; bounce++) {
                int nextMask = 0;
                for (int lane = 0; lane < 4; lane++) {
                    if ((activeMask & (1 << lane)) == 0) continue;
                    traceFirstHit(bOx[lane], bOy[lane], bOz[lane], bDx[lane], bDy[lane], bDz[lane], maxRayDist);
                    if (hitFound) {
                        smpHitCount++;
                        smpPathDistSum += hitDist;
                        smpPathCount++;
                        bTotalDist[lane] += hitDist;

                        float distW = 1.0f / Math.max(hitDist, 1.0f);
                        float normAbs = clamp(1.0f - hitReflBb, 0.02f, 0.95f);
                        smpAbsorptionSum += normAbs * distW;
                        smpAbsorptionWeightSum += distW;

                        float newEnergy = bEnergy[lane] * bounceRetain * clamp(hitReflBb, 0.05f, 0.98f);
                        bEnergy[lane] = newEnergy;
                        if (bTotalDist[lane] < earlyDistCutoff) {
                            smpEarlyEnergy += newEnergy;
                        } else {
                            smpLateEnergy += newEnergy;
                        }

                        if (newEnergy >= 0.02f && bounce < maxBounces) {
                            bNx[lane] = hitNx;
                            bNy[lane] = hitNy;
                            bNz[lane] = hitNz;
                            bHx[lane] = hitX;
                            bHy[lane] = hitY;
                            bHz[lane] = hitZ;
                            nextMask |= (1 << lane);
                        }
                    } else {
                        smpSkyCount++;
                    }
                }
                if (nextMask == 0) break;

                for (int lane = 0; lane < 4; lane++) {
                    if ((nextMask & (1 << lane)) == 0) continue;
                    float nx = bNx[lane], ny = bNy[lane], nz = bNz[lane];
                    float dot2 = (bDx[lane] * nx + bDy[lane] * ny + bDz[lane] * nz) * 2.0f;
                    float rdx = bDx[lane] - nx * dot2;
                    float rdy = bDy[lane] - ny * dot2;
                    float rdz = bDz[lane] - nz * dot2;
                    float rlen = Math.max((float) Math.sqrt(rdx * rdx + rdy * rdy + rdz * rdz), 1.0e-6f);
                    float invR = 1.0f / rlen;
                    bOx[lane] = bHx[lane] + nx * 0.02f;
                    bOy[lane] = bHy[lane] + ny * 0.02f;
                    bOz[lane] = bHz[lane] + nz * 0.02f;
                    bDx[lane] = rdx * invR;
                    bDy[lane] = rdy * invR;
                    bDz[lane] = rdz * invR;
                }
                activeMask = nextMask;
            }
        }

        float totalRays = Math.max(1, smpHitCount + smpSkyCount);
        float instSkyRatio = clamp(smpSkyCount / totalRays, 0.0f, 1.0f);
        float instMfp = smpPathCount > 0
                ? clamp(smpPathDistSum / smpPathCount, 0.5f, Math.max(rawMaxRayDist, 16.0f))
                : Math.max(rawMaxRayDist, 16.0f);
        float instAbs = smpAbsorptionWeightSum > 1.0e-5f
                ? clamp(smpAbsorptionSum / smpAbsorptionWeightSum, 0.02f, 0.95f)
                : 0.25f;
        float totalEnergy = smpEarlyEnergy + smpLateEnergy;
        float instEarlyRatio = totalEnergy > 1.0e-5f ? clamp(smpEarlyEnergy / totalEnergy, 0.0f, 1.0f) : 0.0f;
        float instLateStrength = clamp(smpLateEnergy / totalRays, 0.0f, 1.0f);

        float alpha;
        if (!emaInitialized || resetEma || disableAmort) {
            alpha = 1.0f;
        } else {
            float mdx = lx - emaLastLx;
            float mdy = ly - emaLastLy;
            float mdz = lz - emaLastLz;
            float moveDist = (float) Math.sqrt(mdx * mdx + mdy * mdy + mdz * mdz);
            float base = clamp(emaAlpha, 0.05f, 1.0f);
            alpha = clamp(base + moveDist * 0.35f, base, 0.90f);
        }

        emaMeanFreePath = lerp(emaMeanFreePath, instMfp, alpha);
        emaSkyRatio = lerp(emaSkyRatio, instSkyRatio, alpha);
        emaAvgAbsorption = lerp(emaAvgAbsorption, instAbs, alpha);
        emaEarlyRatio = lerp(emaEarlyRatio, instEarlyRatio, alpha);
        emaLateStrength = lerp(emaLateStrength, instLateStrength, alpha);
        emaLastLx = lx;
        emaLastLy = ly;
        emaLastLz = lz;
        emaInitialized = true;

        // Compute EAXReverb (identical to reverb.rs)
        boolean underwater = (listenerFlags & AcousticProtocol.LISTENER_FLAG_UNDERWATER) != 0;
        float sky = clamp(emaSkyRatio, 0.0f, 1.0f);
        float mfp = clamp(emaMeanFreePath, 0.5f, 200.0f);
        float abs = clamp(emaAvgAbsorption, 0.02f, 0.95f);
        float sabine = clamp(rt60Sabine, 0.05f, 0.5f);

        boolean isIndoors = sky < 0.35f;
        float rawEnc = isIndoors
                ? (1.0f - sky) * clamp(indoorBias, 0.1f, 4.0f) * 0.5f
                : (1.0f - sky) * clamp(outdoorBias, 0.0f, 4.0f);
        float enclosure = underwater ? clamp(Math.max(rawEnc, 0.75f), 0.0f, 1.0f) : clamp(rawEnc, 0.0f, 1.0f);
        float openness = 1.0f - enclosure;

        float roomRadius = clamp(mfp * 0.75f, 1.0f, 100.0f);
        float eyringDenom = Math.max((float) (-Math.log(Math.max(1.0f - abs, 0.05f))), 0.05f);
        float rawRt60 = clamp(sabine * mfp / eyringDenom, 0.1f, 8.0f);

        float roomSizeScale;
        if (roomRadius < 1.5f) roomSizeScale = 0.15f;
        else if (roomRadius < 4.0f) roomSizeScale = 0.40f;
        else if (roomRadius < 12.0f) roomSizeScale = 0.75f;
        else roomSizeScale = 1.0f;

        revDecayTime = underwater
                ? clamp(rawRt60 * 0.65f, 0.15f, 2.5f)
                : clamp(rawRt60 * enclosure * (0.4f + 0.6f * roomSizeScale), 0.1f, 8.0f);

        float airAbs = clamp(1.0f - mfp * clamp(airAbsorptionRate, 0.0f, 0.05f), 0.1f, 1.0f);
        revDecayHfRatio = underwater
                ? 0.18f
                : clamp((1.0f - abs * 0.85f) * airAbs * (0.35f + 0.65f * enclosure), 0.1f, 2.0f);
        revDecayLfRatio = clamp(revDecayHfRatio * 1.2f, 0.1f, 2.0f);

        revReflectionsDelay = clamp(roomRadius / soundSpeed, 0.001f, 0.1f);
        revLateReverbDelay = clamp(revReflectionsDelay * 1.5f + mfp / soundSpeed, 0.005f, 0.1f);

        float intensity = clamp(globalReverbIntensity, 0.0f, 10.0f);
        revReflectionsGain = clamp(emaEarlyRatio * enclosure * roomSizeScale * intensity * 0.65f, 0.0f, 3.0f);
        revLateReverbGain = clamp((0.25f + emaLateStrength) * enclosure * roomSizeScale * intensity * 0.85f, 0.0f, 10.0f);

        float maxGain = clamp(maxOverallGain, 0.0f, 1.0f);
        revGain = clamp(enclosure * roomSizeScale * (0.12f + 0.42f * (1.0f - sky)) * intensity * 0.5f, 0.0f, maxGain);
        revGainHf = underwater
                ? 0.15f
                : clamp((1.0f - abs * 0.75f) * airAbs * (0.25f + 0.75f * enclosure), 0.1f, 1.0f);
        revGainLf = clamp(1.0f - abs * 0.35f, 0.1f, 1.0f);

        revDensity = clamp(lerp(0.3f, 1.0f, enclosure * clamp(1.0f - roomRadius / 100.0f, 0.0f, 1.0f)), 0.1f, 1.0f);
        revDiffusion = clamp(lerp(0.3f, 0.95f, enclosure * (0.5f + 0.5f * (1.0f - emaEarlyRatio))), 0.1f, 1.0f);

        revAirAbsorptionGainHf = clamp(airAbs * enclosure + openness * 0.96f, 0.892f, 1.0f);
        revRoomRolloffFactor = clamp((1.0f - enclosure) * (roomRadius / 50.0f), 0.0f, 1.0f);
        revEchoTime = clamp(roomRadius * 0.004f, 0.075f, 0.25f);
        revEchoDepth = clamp(revDensity * enclosure * 0.15f, 0.0f, 1.0f);
        revModulationTime = clamp(roomRadius * 0.015f, 0.04f, 4.0f);
        revModulationDepth = underwater ? 0.35f : clamp(enclosure * 0.08f, 0.0f, 1.0f);
        revHfReference = clamp(5000.0f - roomRadius * 20.0f, 1000.0f, 20000.0f);
        revLfReference = clamp(250.0f - roomRadius * 2.0f, 20.0f, 1000.0f);
        revSkyRatio = sky;
        revMeanFreePath = mfp;
        revAvgAbsorption = abs;
        revListenerEnclosure = enclosure;
    }

    private void qmcFibonacciDirection(int i, int n, long tickIndex, long rngSeed) {
        double nF = Math.max(1, n);
        double seedU = ((rngSeed * 0x9E3779B97F4A7C15L) >>> 40) / 16_777_216.0;
        double seedV = ((rngSeed * 0xBF58476D1CE4E5B9L) >>> 40) / 16_777_216.0;

        double step = (double) (tickIndex & 0xFFFF_FFFFL);
        double uRot = (seedU + step * R2_A1) - Math.floor(seedU + step * R2_A1);
        double vJit = (seedV + step * R2_A2) - Math.floor(seedV + step * R2_A2);

        double yIdx = clampD(i + 0.5 + (vJit - 0.5) * 0.5, 0.01, nF - 0.01);
        double cosPhi = clampD(1.0 - 2.0 * yIdx / nF, -1.0, 1.0);
        double sinPhi = Math.sqrt(Math.max(0.0, 1.0 - cosPhi * cosPhi));
        double theta = 2.0 * Math.PI * (i / GOLDEN_RATIO + uRot);

        float x = (float) (sinPhi * Math.cos(theta));
        float y = (float) cosPhi;
        float z = (float) (sinPhi * Math.sin(theta));
        float len = Math.max((float) Math.sqrt(x * x + y * y + z * z), 1.0e-6f);
        qmcDirX = x / len;
        qmcDirY = y / len;
        qmcDirZ = z / len;
    }

    private int lookupSourceCache(int qx, int qy, int qz, long worldEpoch, long tick, long ttlTicks,
                                  float lx, float ly, float lz) {
        int slot = hashCoords(qx, qy, qz, SOURCE_CACHE_SLOTS - 1);
        if (!scOccupied[slot] || scQx[slot] != qx || scQy[slot] != qy || scQz[slot] != qz) {
            return -1;
        }
        if (scEpoch[slot] != worldEpoch) return -1;
        long age = tick >= scTick[slot] ? (tick - scTick[slot]) : 0L;
        if (age > ttlTicks) return -1;
        float mdx = lx - scLx[slot];
        float mdy = ly - scLy[slot];
        float mdz = lz - scLz[slot];
        if (mdx * mdx + mdy * mdy + mdz * mdz > 0.25f) return -1;
        return slot;
    }

    private float getOrProbeLocalEnclosure(float sx, float sy, float sz, int sFlags, float dist, float maxDist,
                                           long tick, long ttlTicks, long worldEpoch, float listenerEnc,
                                           boolean cacheDisabled) {
        if ((sFlags & AcousticProtocol.SRC_FLAG_SKIP_LOCAL_PROBE) != 0 || dist > maxDist * 0.65f) {
            return listenerEnc;
        }
        int cx = floorClampedI32(sx) >> 2;
        int cy = floorClampedI32(sy) >> 2;
        int cz = floorClampedI32(sz) >> 2;
        int slot = hashCoords(cx, cy, cz, LOCAL_PROBE_SLOTS - 1);

        if (!cacheDisabled && lpOccupied[slot] && lpCx[slot] == cx && lpCy[slot] == cy && lpCz[slot] == cz
                && lpEpoch[slot] == worldEpoch) {
            long age = tick >= lpTick[slot] ? (tick - lpTick[slot]) : 0L;
            if (age <= ttlTicks) {
                return lpEnclosure[slot];
            }
        }

        float px = (cx << 2) + 2.0f;
        float py = (cy << 2) + 2.0f;
        float pz = (cz << 2) + 2.0f;
        float enclosedSum = 0.0f;
        for (int i = 0; i < 8; i++) {
            traceFirstHit(px, py, pz, PROBE_DX[i], PROBE_DY[i], PROBE_DZ[i], 16.0f);
            if (hitFound) {
                float prox = 1.0f - (hitDist / 16.0f) * 0.4f;
                enclosedSum += prox * (0.4f + 0.6f * hitReflBb);
            }
        }
        float localEnc = clamp(enclosedSum / 8.0f, 0.0f, 1.0f);
        if (!cacheDisabled) {
            lpOccupied[slot] = true;
            lpCx[slot] = cx;
            lpCy[slot] = cy;
            lpCz[slot] = cz;
            lpEpoch[slot] = worldEpoch;
            lpTick[slot] = tick;
            lpEnclosure[slot] = localEnc;
        }
        return localEnc;
    }

    private void computeDiffractionDirection(float lx, float ly, float lz, float sx, float sy, float sz,
                                             float maxDist, float dist, float directGain,
                                             float maxBlocksPerm, float permBase) {
        float dx = sx - lx;
        float dy = sy - ly;
        float dz = sz - lz;
        if (dist < 1.0e-4f) {
            diffDirX = 0.0f;
            diffDirY = 0.0f;
            diffDirZ = 1.0f;
            return;
        }
        float udx = dx / dist;
        float udy = dy / dist;
        float udz = dz / dist;

        if (directGain >= 0.85f || dist > maxDist * 0.65f || dist < 1.5f) {
            diffDirX = udx;
            diffDirY = udy;
            diffDirZ = udz;
            return;
        }

        float rx = -udz;
        float rz = udx;
        float rlen = (float) Math.sqrt(rx * rx + rz * rz);
        if (rlen > 1.0e-4f) {
            rx /= rlen;
            rz /= rlen;
        } else {
            rx = 1.0f;
            rz = 0.0f;
        }

        float probeOffset = clamp(dist * 0.35f, 1.5f, 3.0f);
        float midX = lx + dx * 0.5f;
        float midY = ly + dy * 0.5f;
        float midZ = lz + dz * 0.5f;

        portalX[0] = midX + rx * probeOffset; portalY[0] = midY; portalZ[0] = midZ + rz * probeOffset;
        portalX[1] = midX - rx * probeOffset; portalY[1] = midY; portalZ[1] = midZ - rz * probeOffset;
        portalX[2] = midX; portalY[2] = midY + Math.min(probeOffset, 2.5f); portalZ[2] = midZ;
        portalX[3] = midX; portalY[3] = midY - Math.min(probeOffset, 2.0f); portalZ[3] = midZ;

        float wx = udx * (directGain + 0.05f);
        float wy = udy * (directGain + 0.05f);
        float wz = udz * (directGain + 0.05f);
        float lnBase = (float) Math.log(clamp(permBase, 1.0e-4f, 1.0f));

        for (int p = 0; p < 4; p++) {
            float l2pX = portalX[p] - lx;
            float l2pY = portalY[p] - ly;
            float l2pZ = portalZ[p] - lz;
            float d1 = (float) Math.sqrt(l2pX * l2pX + l2pY * l2pY + l2pZ * l2pZ);
            if (d1 < 0.25f) continue;

            tracePermeationRay(lx, ly, lz, l2pX / d1, l2pY / d1, l2pZ / d1, d1, maxBlocksPerm);
            float abs1 = permAccBb;
            if (abs1 >= maxBlocksPerm) continue;

            float p2sX = sx - portalX[p];
            float p2sY = sy - portalY[p];
            float p2sZ = sz - portalZ[p];
            float d2 = (float) Math.sqrt(p2sX * p2sX + p2sY * p2sY + p2sZ * p2sZ);
            if (d2 < 0.25f) continue;

            tracePermeationRay(portalX[p], portalY[p], portalZ[p], p2sX / d2, p2sY / d2, p2sZ / d2, d2, maxBlocksPerm - abs1);
            float totalAbs = abs1 + permAccBb;
            float pathPenalty = clamp(dist / (d1 + d2), 0.25f, 1.0f);
            float energy = (float) Math.exp(totalAbs * lnBase) * pathPenalty * 0.75f;
            wx += (l2pX / d1) * energy;
            wy += (l2pY / d1) * energy;
            wz += (l2pZ / d1) * energy;
        }

        float wlen = (float) Math.sqrt(wx * wx + wy * wy + wz * wz);
        if (wlen > 1.0e-5f) {
            diffDirX = wx / wlen;
            diffDirY = wy / wlen;
            diffDirZ = wz / wlen;
        } else {
            diffDirX = udx;
            diffDirY = udy;
            diffDirZ = udz;
        }
    }

    private void smoothDirection(long sourceId, long tick, float tx, float ty, float tz, float slerpRate) {
        if (sourceId == 0L || slerpRate >= 0.999f) {
            smoothDirX = tx;
            smoothDirY = ty;
            smoothDirZ = tz;
            return;
        }
        int slot = hashU64(sourceId, DIR_STATE_SLOTS - 1);
        float nx = tx, ny = ty, nz = tz;
        long age = tick >= dsLastTick[slot] ? (tick - dsLastTick[slot]) : 0L;
        if (dsOccupied[slot] && dsSourceId[slot] == sourceId && age <= 20L) {
            float px = dsDirX[slot], py = dsDirY[slot], pz = dsDirZ[slot];
            float dot = clamp(px * tx + py * ty + pz * tz, -1.0f, 1.0f);
            float omega = (float) Math.acos(dot);
            if (omega < 1.0e-4f) {
                nx = tx; ny = ty; nz = tz;
            } else if (omega > (float) Math.PI - 1.0e-3f) {
                float bx = px + (tx - px) * slerpRate;
                float by = py + (ty - py) * slerpRate;
                float bz = pz + (tz - pz) * slerpRate;
                float len = Math.max((float) Math.sqrt(bx * bx + by * by + bz * bz), 1.0e-6f);
                nx = bx / len; ny = by / len; nz = bz / len;
            } else {
                float t = clamp(Math.min(slerpRate, 0.45f / omega), 0.05f, 1.0f);
                float sinO = (float) Math.sin(omega);
                float w0 = (float) Math.sin((1.0f - t) * omega) / sinO;
                float w1 = (float) Math.sin(t * omega) / sinO;
                float rx = px * w0 + tx * w1;
                float ry = py * w0 + ty * w1;
                float rz = pz * w0 + tz * w1;
                float len = Math.max((float) Math.sqrt(rx * rx + ry * ry + rz * rz), 1.0e-6f);
                nx = rx / len; ny = ry / len; nz = rz / len;
            }
        }
        dsOccupied[slot] = true;
        dsSourceId[slot] = sourceId;
        dsLastTick[slot] = tick;
        dsDirX[slot] = nx;
        dsDirY[slot] = ny;
        dsDirZ[slot] = nz;
        smoothDirX = nx;
        smoothDirY = ny;
        smoothDirZ = nz;
    }

    private void computeHybridReverbSend(float maxOverallGain, float sendHfReduction, float localEnc, float directGain) {
        float hybridEnc = clamp(0.55f * revListenerEnclosure + 0.45f * localEnc, 0.0f, 1.0f);
        float wetBoost = 0.65f + 0.35f * (1.0f - directGain);
        sendRevGain = clamp(
                Math.max(revGain, 0.08f * hybridEnc) * (0.4f + 0.6f * hybridEnc) * wetBoost,
                0.0f, clamp(maxOverallGain, 0.0f, 1.0f));
        sendRevGainHf = clamp(
                revGainHf * clamp(sendHfReduction, 0.05f, 1.0f) * (0.35f + 0.65f * directGain),
                0.05f, 1.0f);
    }

    // ==================== 2-Level Hierarchical Analytic 3D DDA ====================

    private void tracePermeationRay(float ox, float oy, float oz, float dx, float dy, float dz,
                                    float totalDist, float maxAbsorption) {
        permAccBb = 0.0f;
        permAccHf = 0.0f;
        if (!Float.isFinite(ox) || !Float.isFinite(oy) || !Float.isFinite(oz)
                || !Float.isFinite(dx) || !Float.isFinite(dy) || !Float.isFinite(dz)
                || !Float.isFinite(totalDist) || totalDist <= 1.0e-5f) {
            return;
        }
        if (dx * dx + dy * dy + dz * dz < 1.0e-10f) return;

        int stepX = dx > 1.0e-8f ? 1 : (dx < -1.0e-8f ? -1 : 0);
        int stepY = dy > 1.0e-8f ? 1 : (dy < -1.0e-8f ? -1 : 0);
        int stepZ = dz > 1.0e-8f ? 1 : (dz < -1.0e-8f ? -1 : 0);
        float invDx = safeInv(dx);
        float invDy = safeInv(dy);
        float invDz = safeInv(dz);

        int endVx = floorClampedI32(ox + dx * totalDist);
        int endVy = floorClampedI32(oy + dy * totalDist);
        int endVz = floorClampedI32(oz + dz * totalDist);

        float t = 0.0f;
        int vx = floorClampedI32(ox);
        int vy = floorClampedI32(oy);
        int vz = floorClampedI32(oz);

        float accBb = 0.0f;
        float accHf = 0.0f;

        for (int step = 0; step < MAX_DDA_STEPS && t < totalDist; step++) {
            int sx = vx >> 4;
            int sy = vy >> 4;
            int sz = vz >> 4;
            AcousticSection sec = grid.getSection(sx, sy, sz);

            if (sec == null || sec.macroMask == 0L) {
                float minX = sx << 4, minY = sy << 4, minZ = sz << 4;
                float tExit = boxExitT(ox, oy, oz, invDx, invDy, invDz, stepX, stepY, stepZ,
                        minX, minX + 16.0f, minY, minY + 16.0f, minZ, minZ + 16.0f);
                t = Math.max(tExit + EPS_STEP, t + EPS_STEP);
                if (t >= totalDist) break;
                vx = floorClampedI32(ox + dx * t);
                vy = floorClampedI32(oy + dy * t);
                vz = floorClampedI32(oz + dz * t);
                continue;
            }

            int lx = vx & 15, ly = vy & 15, lz = vz & 15;
            int mx = lx >> 2, my = ly >> 2, mz = lz >> 2;
            int macroBit = (my << 4) | (mz << 2) | mx;
            if ((sec.macroMask & (1L << macroBit)) == 0L) {
                float minX = (sx << 4) + (mx << 2);
                float minY = (sy << 4) + (my << 2);
                float minZ = (sz << 4) + (mz << 2);
                float tExit = boxExitT(ox, oy, oz, invDx, invDy, invDz, stepX, stepY, stepZ,
                        minX, minX + 4.0f, minY, minY + 4.0f, minZ, minZ + 4.0f);
                t = Math.max(tExit + EPS_STEP, t + EPS_STEP);
                if (t >= totalDist) break;
                vx = floorClampedI32(ox + dx * t);
                vy = floorClampedI32(oy + dy * t);
                vz = floorClampedI32(oz + dz * t);
                continue;
            }

            float tx = stepX > 0 ? (vx + 1.0f - ox) * invDx : (stepX < 0 ? (vx - ox) * invDx : Float.POSITIVE_INFINITY);
            float ty = stepY > 0 ? (vy + 1.0f - oy) * invDy : (stepY < 0 ? (vy - oy) * invDy : Float.POSITIVE_INFINITY);
            float tz = stepZ > 0 ? (vz + 1.0f - oz) * invDz : (stepZ < 0 ? (vz - oz) * invDz : Float.POSITIVE_INFINITY);

            float tNext = Math.min(tx, Math.min(ty, tz));
            float tSegEnd = Math.min(tNext, totalDist);
            float segLen = Math.max(0.0f, tSegEnd - t);

            if (!(vx == endVx && vy == endVy && vz == endVz) && segLen > 0.0f) {
                short packed = sec.getVoxelUnchecked(lx, ly, lz);
                if (packed != 0 && AcousticVoxel.isSolidOccluder(packed)) {
                    int sc = AcousticVoxel.shapeClass(packed);
                    float effLen = 0.0f;
                    if (sc == AcousticVoxel.SHAPE_FULL_CUBE || sc == AcousticVoxel.SHAPE_FLUID) {
                        effLen = segLen;
                    } else if (sc == AcousticVoxel.SHAPE_BOTTOM_SLAB) {
                        if (intersectAabbClipped(ox, oy, oz, invDx, invDy, invDz,
                                vx, vx + 1.0f, vy, vy + 0.5f, vz, vz + 1.0f, t, tSegEnd)) {
                            effLen = Math.max(0.0f, aabbExit - aabbEnter);
                        }
                    } else if (sc == AcousticVoxel.SHAPE_TOP_SLAB) {
                        if (intersectAabbClipped(ox, oy, oz, invDx, invDy, invDz,
                                vx, vx + 1.0f, vy + 0.5f, vy + 1.0f, vz, vz + 1.0f, t, tSegEnd)) {
                            effLen = Math.max(0.0f, aabbExit - aabbEnter);
                        }
                    } else if (sc == AcousticVoxel.SHAPE_THIN_PANE) {
                        effLen = segLen * THIN_PANE_FACTOR;
                    } else if (sc == AcousticVoxel.SHAPE_PARTIAL) {
                        effLen = segLen * PARTIAL_BLOCK_FACTOR;
                    }
                    if (effLen > 0.0f) {
                        int aIdx = AcousticVoxel.absorptionIdx(packed);
                        accBb += effLen * absBb[aIdx];
                        accHf += effLen * absHf[aIdx];
                        if (accBb >= maxAbsorption) {
                            accBb = maxAbsorption;
                            break;
                        }
                    }
                }
            }

            if (tNext >= totalDist) break;
            if (tx <= ty && tx <= tz) {
                vx += stepX;
                t = Math.max(tx, t + 1.0e-6f);
            } else if (ty <= tz) {
                vy += stepY;
                t = Math.max(ty, t + 1.0e-6f);
            } else {
                vz += stepZ;
                t = Math.max(tz, t + 1.0e-6f);
            }
        }
        permAccBb = accBb;
        permAccHf = accHf;
    }

    private void traceFirstHit(float ox, float oy, float oz, float dx, float dy, float dz, float maxDist) {
        hitFound = false;
        hitDist = maxDist;
        if (!Float.isFinite(ox) || !Float.isFinite(oy) || !Float.isFinite(oz)
                || !Float.isFinite(dx) || !Float.isFinite(dy) || !Float.isFinite(dz)
                || !Float.isFinite(maxDist) || maxDist <= 1.0e-5f) {
            return;
        }
        if (dx * dx + dy * dy + dz * dz < 1.0e-10f) return;

        int stepX = dx > 1.0e-8f ? 1 : (dx < -1.0e-8f ? -1 : 0);
        int stepY = dy > 1.0e-8f ? 1 : (dy < -1.0e-8f ? -1 : 0);
        int stepZ = dz > 1.0e-8f ? 1 : (dz < -1.0e-8f ? -1 : 0);
        float invDx = safeInv(dx);
        float invDy = safeInv(dy);
        float invDz = safeInv(dz);

        float t = 0.0f;
        int vx = floorClampedI32(ox);
        int vy = floorClampedI32(oy);
        int vz = floorClampedI32(oz);
        float entryNx = -dx, entryNy = -dy, entryNz = -dz;

        for (int step = 0; step < MAX_DDA_STEPS && t < maxDist; step++) {
            int sx = vx >> 4, sy = vy >> 4, sz = vz >> 4;
            AcousticSection sec = grid.getSection(sx, sy, sz);

            if (sec == null || sec.macroMask == 0L) {
                float minX = sx << 4, minY = sy << 4, minZ = sz << 4;
                boxExitWithNormal(ox, oy, oz, invDx, invDy, invDz, stepX, stepY, stepZ,
                        minX, minX + 16.0f, minY, minY + 16.0f, minZ, minZ + 16.0f);
                t = Math.max(boxExitT + EPS_STEP, t + EPS_STEP);
                if (t >= maxDist) break;
                entryNx = boxExitNx; entryNy = boxExitNy; entryNz = boxExitNz;
                vx = floorClampedI32(ox + dx * t);
                vy = floorClampedI32(oy + dy * t);
                vz = floorClampedI32(oz + dz * t);
                continue;
            }

            int lx = vx & 15, ly = vy & 15, lz = vz & 15;
            int mx = lx >> 2, my = ly >> 2, mz = lz >> 2;
            int macroBit = (my << 4) | (mz << 2) | mx;
            if ((sec.macroMask & (1L << macroBit)) == 0L) {
                float minX = (sx << 4) + (mx << 2);
                float minY = (sy << 4) + (my << 2);
                float minZ = (sz << 4) + (mz << 2);
                boxExitWithNormal(ox, oy, oz, invDx, invDy, invDz, stepX, stepY, stepZ,
                        minX, minX + 4.0f, minY, minY + 4.0f, minZ, minZ + 4.0f);
                t = Math.max(boxExitT + EPS_STEP, t + EPS_STEP);
                if (t >= maxDist) break;
                entryNx = boxExitNx; entryNy = boxExitNy; entryNz = boxExitNz;
                vx = floorClampedI32(ox + dx * t);
                vy = floorClampedI32(oy + dy * t);
                vz = floorClampedI32(oz + dz * t);
                continue;
            }

            float tx = stepX > 0 ? (vx + 1.0f - ox) * invDx : (stepX < 0 ? (vx - ox) * invDx : Float.POSITIVE_INFINITY);
            float ty = stepY > 0 ? (vy + 1.0f - oy) * invDy : (stepY < 0 ? (vy - oy) * invDy : Float.POSITIVE_INFINITY);
            float tz = stepZ > 0 ? (vz + 1.0f - oz) * invDz : (stepZ < 0 ? (vz - oz) * invDz : Float.POSITIVE_INFINITY);
            float tNext = Math.min(tx, Math.min(ty, tz));
            float tSegEnd = Math.min(tNext, maxDist);

            short packed = sec.getVoxelUnchecked(lx, ly, lz);
            if (packed != 0 && AcousticVoxel.isReflective(packed)) {
                int sc = AcousticVoxel.shapeClass(packed);
                int rIdx = AcousticVoxel.reflectivityIdx(packed);
                if (sc == AcousticVoxel.SHAPE_BOTTOM_SLAB) {
                    if (intersectAabbClipped(ox, oy, oz, invDx, invDy, invDz,
                            vx, vx + 1.0f, vy, vy + 0.5f, vz, vz + 1.0f, t, tSegEnd)) {
                        hitFound = true;
                        hitDist = aabbEnter;
                        hitX = ox + dx * aabbEnter;
                        hitY = oy + dy * aabbEnter;
                        hitZ = oz + dz * aabbEnter;
                        boolean hasN = aabbNx != 0f || aabbNy != 0f || aabbNz != 0f;
                        hitNx = hasN ? aabbNx : entryNx;
                        hitNy = hasN ? aabbNy : entryNy;
                        hitNz = hasN ? aabbNz : entryNz;
                        hitReflBb = reflBb[rIdx];
                        return;
                    }
                } else if (sc == AcousticVoxel.SHAPE_TOP_SLAB) {
                    if (intersectAabbClipped(ox, oy, oz, invDx, invDy, invDz,
                            vx, vx + 1.0f, vy + 0.5f, vy + 1.0f, vz, vz + 1.0f, t, tSegEnd)) {
                        hitFound = true;
                        hitDist = aabbEnter;
                        hitX = ox + dx * aabbEnter;
                        hitY = oy + dy * aabbEnter;
                        hitZ = oz + dz * aabbEnter;
                        boolean hasN = aabbNx != 0f || aabbNy != 0f || aabbNz != 0f;
                        hitNx = hasN ? aabbNx : entryNx;
                        hitNy = hasN ? aabbNy : entryNy;
                        hitNz = hasN ? aabbNz : entryNz;
                        hitReflBb = reflBb[rIdx];
                        return;
                    }
                } else if (sc != AcousticVoxel.SHAPE_FLUID) {
                    hitFound = true;
                    hitDist = t;
                    hitX = ox + dx * t;
                    hitY = oy + dy * t;
                    hitZ = oz + dz * t;
                    hitNx = entryNx;
                    hitNy = entryNy;
                    hitNz = entryNz;
                    hitReflBb = reflBb[rIdx];
                    return;
                }
            }

            if (tNext >= maxDist) break;
            if (tx <= ty && tx <= tz) {
                vx += stepX;
                entryNx = -stepX; entryNy = 0f; entryNz = 0f;
                t = Math.max(tx, t + 1.0e-6f);
            } else if (ty <= tz) {
                vy += stepY;
                entryNx = 0f; entryNy = -stepY; entryNz = 0f;
                t = Math.max(ty, t + 1.0e-6f);
            } else {
                vz += stepZ;
                entryNx = 0f; entryNy = 0f; entryNz = -stepZ;
                t = Math.max(tz, t + 1.0e-6f);
            }
        }
    }

    private static float boxExitT(float ox, float oy, float oz, float invDx, float invDy, float invDz,
                                  int stepX, int stepY, int stepZ,
                                  float minX, float maxX, float minY, float maxY, float minZ, float maxZ) {
        float tx = stepX > 0 ? (maxX - ox) * invDx : (stepX < 0 ? (minX - ox) * invDx : Float.POSITIVE_INFINITY);
        float ty = stepY > 0 ? (maxY - oy) * invDy : (stepY < 0 ? (minY - oy) * invDy : Float.POSITIVE_INFINITY);
        float tz = stepZ > 0 ? (maxZ - oz) * invDz : (stepZ < 0 ? (minZ - oz) * invDz : Float.POSITIVE_INFINITY);
        return Math.min(tx, Math.min(ty, tz));
    }

    private void boxExitWithNormal(float ox, float oy, float oz, float invDx, float invDy, float invDz,
                                   int stepX, int stepY, int stepZ,
                                   float minX, float maxX, float minY, float maxY, float minZ, float maxZ) {
        float tx = stepX > 0 ? (maxX - ox) * invDx : (stepX < 0 ? (minX - ox) * invDx : Float.POSITIVE_INFINITY);
        float ty = stepY > 0 ? (maxY - oy) * invDy : (stepY < 0 ? (minY - oy) * invDy : Float.POSITIVE_INFINITY);
        float tz = stepZ > 0 ? (maxZ - oz) * invDz : (stepZ < 0 ? (minZ - oz) * invDz : Float.POSITIVE_INFINITY);
        if (tx <= ty && tx <= tz) {
            boxExitT = tx; boxExitNx = -stepX; boxExitNy = 0f; boxExitNz = 0f;
        } else if (ty <= tz) {
            boxExitT = ty; boxExitNx = 0f; boxExitNy = -stepY; boxExitNz = 0f;
        } else {
            boxExitT = tz; boxExitNx = 0f; boxExitNy = 0f; boxExitNz = -stepZ;
        }
    }

    private boolean intersectAabbClipped(float ox, float oy, float oz, float invDx, float invDy, float invDz,
                                         float minX, float maxX, float minY, float maxY, float minZ, float maxZ,
                                         float tMinClip, float tMaxClip) {
        float tEnter = tMinClip;
        float tExit = tMaxClip;
        float nx = 0f, ny = 0f, nz = 0f;

        if (Float.isFinite(invDx)) {
            float t1 = (minX - ox) * invDx;
            float t2 = (maxX - ox) * invDx;
            float tmin, tmax, fn;
            if (t1 <= t2) { tmin = t1; tmax = t2; fn = -1f; } else { tmin = t2; tmax = t1; fn = 1f; }
            if (tmin > tEnter) { tEnter = tmin; nx = fn; ny = 0f; nz = 0f; }
            if (tmax < tExit) tExit = tmax;
            if (tEnter > tExit) return false;
        } else if (ox < minX || ox > maxX) {
            return false;
        }

        if (Float.isFinite(invDy)) {
            float t1 = (minY - oy) * invDy;
            float t2 = (maxY - oy) * invDy;
            float tmin, tmax, fn;
            if (t1 <= t2) { tmin = t1; tmax = t2; fn = -1f; } else { tmin = t2; tmax = t1; fn = 1f; }
            if (tmin > tEnter) { tEnter = tmin; nx = 0f; ny = fn; nz = 0f; }
            if (tmax < tExit) tExit = tmax;
            if (tEnter > tExit) return false;
        } else if (oy < minY || oy > maxY) {
            return false;
        }

        if (Float.isFinite(invDz)) {
            float t1 = (minZ - oz) * invDz;
            float t2 = (maxZ - oz) * invDz;
            float tmin, tmax, fn;
            if (t1 <= t2) { tmin = t1; tmax = t2; fn = -1f; } else { tmin = t2; tmax = t1; fn = 1f; }
            if (tmin > tEnter) { tEnter = tmin; nx = 0f; ny = 0f; nz = fn; }
            if (tmax < tExit) tExit = tmax;
            if (tEnter > tExit) return false;
        } else if (oz < minZ || oz > maxZ) {
            return false;
        }

        if (tExit > tEnter) {
            aabbEnter = tEnter;
            aabbExit = tExit;
            aabbNx = nx;
            aabbNy = ny;
            aabbNz = nz;
            return true;
        }
        return false;
    }

    private void resetReverbScratch() {
        revDecayTime = 0f; revDecayHfRatio = 0f; revDecayLfRatio = 0f; revDensity = 0f; revDiffusion = 0f;
        revGain = 0f; revGainHf = 0f; revGainLf = 0f; revReflectionsGain = 0f; revReflectionsDelay = 0f;
        revLateReverbGain = 0f; revLateReverbDelay = 0f; revAirAbsorptionGainHf = 0f; revRoomRolloffFactor = 0f;
        revEchoTime = 0f; revEchoDepth = 0f; revModulationTime = 0f; revModulationDepth = 0f;
        revHfReference = 0f; revLfReference = 0f; revSkyRatio = 0f; revMeanFreePath = 0f;
        revAvgAbsorption = 0f; revListenerEnclosure = 0f;
    }

    private void writeOutHeader(ByteBuffer out, int statusCode, int processedSources,
                                int cacheHits, int cacheMisses, int lastTickNanos) {
        out.putInt(AcousticProtocol.OUT_ABI_VERSION, AcousticProtocol.ABI_VERSION);
        out.putInt(AcousticProtocol.OUT_STATUS_CODE, statusCode);
        out.putInt(AcousticProtocol.OUT_PROCESSED_SOURCES, processedSources);
        out.putInt(AcousticProtocol.OUT_LOADED_SECTIONS, grid.getLoadedSections());
        out.putInt(AcousticProtocol.OUT_CACHE_HITS, cacheHits);
        out.putInt(AcousticProtocol.OUT_CACHE_MISSES, cacheMisses);
        out.putInt(AcousticProtocol.OUT_SIMD_TIER, AcousticProtocol.SIMD_JAVA_FALLBACK);
        out.putInt(AcousticProtocol.OUT_LAST_TICK_NANOS, lastTickNanos);

        out.putFloat(AcousticProtocol.OUT_DECAY_TIME, revDecayTime);
        out.putFloat(AcousticProtocol.OUT_DECAY_HF_RATIO, revDecayHfRatio);
        out.putFloat(AcousticProtocol.OUT_DECAY_LF_RATIO, revDecayLfRatio);
        out.putFloat(AcousticProtocol.OUT_DENSITY, revDensity);
        out.putFloat(AcousticProtocol.OUT_DIFFUSION, revDiffusion);
        out.putFloat(AcousticProtocol.OUT_GAIN, revGain);
        out.putFloat(AcousticProtocol.OUT_GAIN_HF, revGainHf);
        out.putFloat(AcousticProtocol.OUT_GAIN_LF, revGainLf);
        out.putFloat(AcousticProtocol.OUT_REFLECTIONS_GAIN, revReflectionsGain);
        out.putFloat(AcousticProtocol.OUT_REFLECTIONS_DELAY, revReflectionsDelay);
        out.putFloat(AcousticProtocol.OUT_LATE_REVERB_GAIN, revLateReverbGain);
        out.putFloat(AcousticProtocol.OUT_LATE_REVERB_DELAY, revLateReverbDelay);
        out.putFloat(AcousticProtocol.OUT_AIR_ABSORPTION_GAIN_HF, revAirAbsorptionGainHf);
        out.putFloat(AcousticProtocol.OUT_ROOM_ROLLOFF_FACTOR, revRoomRolloffFactor);
        out.putFloat(AcousticProtocol.OUT_ECHO_TIME, revEchoTime);
        out.putFloat(AcousticProtocol.OUT_ECHO_DEPTH, revEchoDepth);
        out.putFloat(AcousticProtocol.OUT_MODULATION_TIME, revModulationTime);
        out.putFloat(AcousticProtocol.OUT_MODULATION_DEPTH, revModulationDepth);
        out.putFloat(AcousticProtocol.OUT_HF_REFERENCE, revHfReference);
        out.putFloat(AcousticProtocol.OUT_LF_REFERENCE, revLfReference);
        out.putFloat(AcousticProtocol.OUT_SKY_RATIO, revSkyRatio);
        out.putFloat(AcousticProtocol.OUT_MEAN_FREE_PATH, revMeanFreePath);
        out.putFloat(AcousticProtocol.OUT_AVG_ABSORPTION, revAvgAbsorption);
        out.putFloat(AcousticProtocol.OUT_LISTENER_ENCLOSURE, revListenerEnclosure);
    }

    @Override
    public int getSimdTier() {
        return AcousticProtocol.SIMD_JAVA_FALLBACK;
    }

    @Override
    public String getBackendName() {
        return "Java Fallback";
    }

    @Override
    public boolean isNative() {
        return false;
    }

    @Override
    public void close() {
        clearWorld();
    }
}
