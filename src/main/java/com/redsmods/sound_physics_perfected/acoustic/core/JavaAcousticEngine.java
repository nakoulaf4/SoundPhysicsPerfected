package com.redsmods.sound_physics_perfected.acoustic.core;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Pure-Java 17/21 zero-allocation fallback engine (ABI v2) mirroring `native/spp-native`
 * mathematics identically:
 * - Sliding 16x16x16 toroidal voxel world + 16-material SPR-calibrated LUT
 * - 9-ray occlusion variation with center-ray zero-occlusion fast-path & 2-level hierarchical DDA
 * - Per-source multi-bounce Fibonacci sphere raytracing -> 4-band EFX reverb sends (0.15s/0.55s/1.68s/4.14s)
 * - Shared-airspace bounce-to-listener LOS -> doorway/cave echo bleed + 3D redirection + slerp
 * - Outdoor 4-portal diffraction fallback
 * - 2x2x2 spatial cache with intra-frame dedup & TTL/epoch/listener invalidation
 * - Temporally amortized QMC listener room pass (skippable via ENGINE_FLAG_SKIP_LISTENER_PASS)
 *
 * All working SoA arrays are preallocated once so hot-loop {@link #tickFrame} performs 0 heap allocations.
 */
public final class JavaAcousticEngine implements AcousticEngine {
    private static final float EPS_STEP = 1.0e-4f;
    private static final int MAX_DDA_STEPS = 512;
    private static final float PHI_F32 = 1.618_034f;
    private static final float GOLDEN_ANGLE_F32 = (float) (PHI_F32 * Math.PI * 2.0);

    private static final double R2_A1 = 0.754_877_666_246_692_7;
    private static final double R2_A2 = 0.569_840_290_998_053_2;
    private static final double GOLDEN_RATIO = (1.0 + Math.sqrt(5.0)) * 0.5;

    private static final int SOURCE_CACHE_SLOTS = 512;
    private static final int DIR_STATE_SLOTS = 512;
    private static final float[] SIGN_PAIR = {-1.0f, 1.0f};

    private final ToroidalSectionGrid grid = new ToroidalSectionGrid();
    private final float[] absBb = new float[AcousticVoxel.MATERIAL_COUNT];
    private final float[] absHf = new float[AcousticVoxel.MATERIAL_COUNT];
    private final float[] reflBb = new float[AcousticVoxel.MATERIAL_COUNT];
    private final float[] reflHf = new float[AcousticVoxel.MATERIAL_COUNT];

    // EMA listener room state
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

    // Persistent last EAXReverb output fields
    private float revDecayTime, revDecayHfRatio, revDecayLfRatio, revDensity, revDiffusion;
    private float revGain, revGainHf, revGainLf, revReflectionsGain, revReflectionsDelay;
    private float revLateReverbGain, revLateReverbDelay, revAirAbsorptionGainHf, revRoomRolloffFactor;
    private float revEchoTime, revEchoDepth, revModulationTime, revModulationDepth;
    private float revHfReference, revLfReference, revSkyRatio, revMeanFreePath, revAvgAbsorption, revListenerEnclosure;

    // Scratch DDA result registers (0 allocations)
    private boolean hitFound;
    private float hitDist, hitX, hitY, hitZ, hitNx, hitNy, hitNz, hitReflBb;
    private int hitVx, hitVy, hitVz;
    private float aabbEnter, aabbExit, aabbNx, aabbNy, aabbNz;
    private float boxExitT, boxExitNx, boxExitNy, boxExitNz;
    private float qmcDirX, qmcDirY, qmcDirZ;
    private float smoothDirX, smoothDirY, smoothDirZ;

    // Scratch per-source eval registers
    private float evDirectGain, evDirectGainHf;
    private float evSendG0, evSendG1, evSendG2, evSendG3;
    private float evSendC0, evSendC1, evSendC2, evSendC3;
    private float evDirX, evDirY, evDirZ;
    private float evOcclusion, evSharedAirspace;
    private boolean evRedirected, evSourceUnderwater;
    private final float[] bounceReflSum = new float[8];
    private final float[] portalX = new float[4];
    private final float[] portalY = new float[4];
    private final float[] portalZ = new float[4];
    private float portalDirX, portalDirY, portalDirZ;
    private boolean portalDidBend;

    // Preallocated 2x2x2 spatial source cache (SoA)
    private final boolean[] scOccupied = new boolean[SOURCE_CACHE_SLOTS];
    private final int[] scQx = new int[SOURCE_CACHE_SLOTS];
    private final int[] scQy = new int[SOURCE_CACHE_SLOTS];
    private final int[] scQz = new int[SOURCE_CACHE_SLOTS];
    private final boolean[] scBlockFlag = new boolean[SOURCE_CACHE_SLOTS];
    private final long[] scEpoch = new long[SOURCE_CACHE_SLOTS];
    private final long[] scTick = new long[SOURCE_CACHE_SLOTS];
    private final float[] scLx = new float[SOURCE_CACHE_SLOTS];
    private final float[] scLy = new float[SOURCE_CACHE_SLOTS];
    private final float[] scLz = new float[SOURCE_CACHE_SLOTS];
    private final float[] scDirectGain = new float[SOURCE_CACHE_SLOTS];
    private final float[] scDirectGainHf = new float[SOURCE_CACHE_SLOTS];
    private final float[] scSendG0 = new float[SOURCE_CACHE_SLOTS];
    private final float[] scSendG1 = new float[SOURCE_CACHE_SLOTS];
    private final float[] scSendG2 = new float[SOURCE_CACHE_SLOTS];
    private final float[] scSendG3 = new float[SOURCE_CACHE_SLOTS];
    private final float[] scSendC0 = new float[SOURCE_CACHE_SLOTS];
    private final float[] scSendC1 = new float[SOURCE_CACHE_SLOTS];
    private final float[] scSendC2 = new float[SOURCE_CACHE_SLOTS];
    private final float[] scSendC3 = new float[SOURCE_CACHE_SLOTS];
    private final float[] scDirX = new float[SOURCE_CACHE_SLOTS];
    private final float[] scDirY = new float[SOURCE_CACHE_SLOTS];
    private final float[] scDirZ = new float[SOURCE_CACHE_SLOTS];
    private final float[] scOcc = new float[SOURCE_CACHE_SLOTS];
    private final float[] scShared = new float[SOURCE_CACHE_SLOTS];
    private final boolean[] scRedir = new boolean[SOURCE_CACHE_SLOTS];
    private final boolean[] scUnderwater = new boolean[SOURCE_CACHE_SLOTS];

    // Intra-frame dedup table (SoA)
    private final int[] cellRepSlot = new int[SOURCE_CACHE_SLOTS];
    private final int[] uQx = new int[AcousticProtocol.MAX_SOURCES];
    private final int[] uQy = new int[AcousticProtocol.MAX_SOURCES];
    private final int[] uQz = new int[AcousticProtocol.MAX_SOURCES];
    private final boolean[] uBlockFlag = new boolean[AcousticProtocol.MAX_SOURCES];
    private final float[] uDirectGain = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] uDirectGainHf = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] uSendG0 = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] uSendG1 = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] uSendG2 = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] uSendG3 = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] uSendC0 = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] uSendC1 = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] uSendC2 = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] uSendC3 = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] uDirX = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] uDirY = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] uDirZ = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] uOcc = new float[AcousticProtocol.MAX_SOURCES];
    private final float[] uShared = new float[AcousticProtocol.MAX_SOURCES];
    private final boolean[] uRedir = new boolean[AcousticProtocol.MAX_SOURCES];
    private final boolean[] uUnderwater = new boolean[AcousticProtocol.MAX_SOURCES];

    // Preallocated per-source slerp direction state (SoA)
    private final boolean[] dsOccupied = new boolean[DIR_STATE_SLOTS];
    private final long[] dsSourceId = new long[DIR_STATE_SLOTS];
    private final long[] dsLastTick = new long[DIR_STATE_SLOTS];
    private final float[] dsDirX = new float[DIR_STATE_SLOTS];
    private final float[] dsDirY = new float[DIR_STATE_SLOTS];
    private final float[] dsDirZ = new float[DIR_STATE_SLOTS];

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
                reflBb[i] = sanitizeNonNeg(materialLutBuf.getFloat(128 + i * 4), reflBb[i], 4.0f);
                reflHf[i] = sanitizeNonNeg(materialLutBuf.getFloat(192 + i * 4), reflHf[i], 4.0f);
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
    public void uploadSectionsBatch(int count, ByteBuffer batchBuf) {
        if (count <= 0 || batchBuf == null) return;
        grid.uploadSectionsBatch(count, batchBuf);
    }

    @Override
    public void unloadSection(int sx, int sy, int sz) {
        grid.unloadSection(sx, sy, sz);
    }

    @Override
    public void updateBlocksBatch(int count, ByteBuffer deltasBuf) {
        if (count <= 0 || deltasBuf == null) return;
        grid.updateBlocksBatch(count, deltasBuf);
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
        resetReverbScratch();
        Arrays.fill(scOccupied, false);
        Arrays.fill(dsOccupied, false);
    }

    @Override
    public void tickFrame(ByteBuffer frameInBuf, ByteBuffer frameOutBuf) {
        long tStart = System.nanoTime();

        if (frameOutBuf == null || frameOutBuf.capacity() < AcousticProtocol.FRAME_OUT_HEADER_BYTES) {
            return;
        }
        if (frameInBuf == null || frameInBuf.capacity() < AcousticProtocol.FRAME_IN_HEADER_BYTES) {
            resetReverbScratch();
            writeOutHeader(frameOutBuf, AcousticProtocol.STATUS_ERR_BUFFER_TOO_SMALL, 0, 0, 0, 0);
            return;
        }

        int abi = frameInBuf.getInt(AcousticProtocol.IN_ABI_VERSION);
        if (abi != AcousticProtocol.ABI_VERSION) {
            resetReverbScratch();
            writeOutHeader(frameOutBuf, AcousticProtocol.STATUS_ERR_ABI_MISMATCH, 0, 0, 0, 0);
            return;
        }

        int sourceCount = Math.min(Math.max(0, frameInBuf.getInt(AcousticProtocol.IN_SOURCE_COUNT)), AcousticProtocol.MAX_SOURCES);
        int reqIn = AcousticProtocol.FRAME_IN_HEADER_BYTES + sourceCount * AcousticProtocol.SOURCE_IN_STRIDE;
        int reqOut = AcousticProtocol.FRAME_OUT_HEADER_BYTES + sourceCount * AcousticProtocol.SOURCE_OUT_STRIDE;
        if (frameInBuf.capacity() < reqIn || frameOutBuf.capacity() < reqOut) {
            resetReverbScratch();
            writeOutHeader(frameOutBuf, AcousticProtocol.STATUS_ERR_BUFFER_TOO_SMALL, 0, 0, 0, 0);
            return;
        }

        long tickIndex = frameInBuf.getLong(AcousticProtocol.IN_TICK_INDEX);
        float lx = frameInBuf.getFloat(AcousticProtocol.IN_LISTENER_X);
        float ly = frameInBuf.getFloat(AcousticProtocol.IN_LISTENER_Y);
        float lz = frameInBuf.getFloat(AcousticProtocol.IN_LISTENER_Z);
        if (!(Float.isFinite(lx) && Float.isFinite(ly) && Float.isFinite(lz))) {
            resetReverbScratch();
            writeOutHeader(frameOutBuf, AcousticProtocol.STATUS_ERR_INVALID_INPUT, 0, 0, 0, 0);
            return;
        }

        int listenerFlags = frameInBuf.getInt(AcousticProtocol.IN_LISTENER_FLAGS);
        float maxRayDist = frameInBuf.getFloat(AcousticProtocol.IN_MAX_RAY_DIST);
        int raysPerTick = frameInBuf.getInt(AcousticProtocol.IN_RAYS_PER_TICK);
        int maxBounces = frameInBuf.getInt(AcousticProtocol.IN_MAX_BOUNCES);
        float blockAbsorption = frameInBuf.getFloat(AcousticProtocol.IN_BLOCK_ABSORPTION);
        float occlusionVariation = frameInBuf.getFloat(AcousticProtocol.IN_OCCLUSION_VARIATION);
        float maxOcclusion = frameInBuf.getFloat(AcousticProtocol.IN_MAX_OCCLUSION);
        float emaAlpha = frameInBuf.getFloat(AcousticProtocol.IN_EMA_ALPHA);
        float cacheTtlTicks = frameInBuf.getFloat(AcousticProtocol.IN_CACHE_TTL_TICKS);
        float reverbDistance = clamp(frameInBuf.getFloat(AcousticProtocol.IN_REVERB_DISTANCE), 0.1f, 16.0f);
        float globalReverbIntensity = frameInBuf.getFloat(AcousticProtocol.IN_GLOBAL_REVERB_INTENSITY);
        float reverbAttenuationDist = frameInBuf.getFloat(AcousticProtocol.IN_REVERB_ATTENUATION_DIST);
        float underwaterFilter = frameInBuf.getFloat(AcousticProtocol.IN_UNDERWATER_FILTER);
        float nonFullOccFactor = frameInBuf.getFloat(AcousticProtocol.IN_NON_FULL_OCCLUSION_FACTOR);
        float soundSpeed = frameInBuf.getFloat(AcousticProtocol.IN_SOUND_SPEED);
        float rt60Sabine = frameInBuf.getFloat(AcousticProtocol.IN_RT60_SABINE_CONSTANT);
        int sourceRays = frameInBuf.getInt(AcousticProtocol.IN_SOURCE_RAYS);
        int sourceBounces = frameInBuf.getInt(AcousticProtocol.IN_SOURCE_BOUNCES);
        long rngSeed = frameInBuf.getLong(AcousticProtocol.IN_RNG_SEED);
        float slerpRate = clamp(frameInBuf.getFloat(AcousticProtocol.IN_DIRECTION_SLERP_RATE), 0.05f, 1.0f);
        int reservedFlags = frameInBuf.getInt(AcousticProtocol.IN_RESERVED_FLAGS);

        // 1. Optional listener QMC room metrics pass
        if ((reservedFlags & AcousticProtocol.ENGINE_FLAG_SKIP_LISTENER_PASS) == 0) {
            computeListenerReverb(
                    lx, ly, lz, listenerFlags, reservedFlags, tickIndex, rngSeed,
                    maxRayDist, raysPerTick, maxBounces, emaAlpha,
                    globalReverbIntensity, soundSpeed, rt60Sabine
            );
        }

        // 2. Per-source SPR-grade evaluation with 2x2x2 spatial cache & intra-frame dedup
        int cacheHits = 0;
        int cacheMisses = 0;
        boolean cacheDisabled = (reservedFlags & AcousticProtocol.ENGINE_FLAG_DISABLE_CACHE) != 0;
        long ttlTicks = (long) Math.max(0.0f, cacheTtlTicks);
        long worldEpoch = grid.getWorldEpoch();
        float maxProcDist = Math.max(64.0f, maxRayDist) * 2.0f;

        Arrays.fill(cellRepSlot, -1);
        int uniqueCount = 0;

        for (int idx = 0; idx < sourceCount; idx++) {
            int inOff = AcousticProtocol.FRAME_IN_HEADER_BYTES + idx * AcousticProtocol.SOURCE_IN_STRIDE;
            long sid = frameInBuf.getLong(inOff + AcousticProtocol.SRC_IN_ID);
            float sx = frameInBuf.getFloat(inOff + AcousticProtocol.SRC_IN_X);
            float sy = frameInBuf.getFloat(inOff + AcousticProtocol.SRC_IN_Y);
            float sz = frameInBuf.getFloat(inOff + AcousticProtocol.SRC_IN_Z);
            float sMaxDist = frameInBuf.getFloat(inOff + AcousticProtocol.SRC_IN_MAX_DIST);
            int sFlags = frameInBuf.getInt(inOff + AcousticProtocol.SRC_IN_FLAGS);

            int outOff = AcousticProtocol.FRAME_OUT_HEADER_BYTES + idx * AcousticProtocol.SOURCE_OUT_STRIDE;

            if (!(Float.isFinite(sx) && Float.isFinite(sy) && Float.isFinite(sz))) {
                writeSourceOut(frameOutBuf, outOff, sid, 1.0f, 1.0f,
                        0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, lx, ly, lz, 0f, 0f, 0);
                continue;
            }

            float dx = sx - lx;
            float dy = sy - ly;
            float dz = sz - lz;
            float dist = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            float maxDist = (Float.isFinite(sMaxDist) && sMaxDist > 0.0f) ? sMaxDist : 64.0f;

            if (dist > maxProcDist) {
                writeSourceOut(frameOutBuf, outOff, sid, 1.0f, 1.0f,
                        0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, sx, sy, sz, 0f, 0f, 0);
                continue;
            }

            int qx = floorClampedI32(sx) >> 1;
            int qy = floorClampedI32(sy) >> 1;
            int qz = floorClampedI32(sz) >> 1;
            boolean blockFlag = (sFlags & AcousticProtocol.SRC_FLAG_BLOCK_SOUND) != 0;
            boolean forceRefresh = (sFlags & AcousticProtocol.SRC_FLAG_FORCE_REFRESH) != 0;
            int slot = hashCoords(qx, qy, qz, SOURCE_CACHE_SLOTS - 1);

            boolean hit = false;
            if (!cacheDisabled && !forceRefresh) {
                int rep = cellRepSlot[slot];
                if (rep >= 0 && uQx[rep] == qx && uQy[rep] == qy && uQz[rep] == qz && uBlockFlag[rep] == blockFlag) {
                    cacheHits++;
                    loadEvalFromUnique(rep);
                    hit = true;
                } else if (lookupSourceCache(slot, qx, qy, qz, blockFlag, worldEpoch, tickIndex, ttlTicks, lx, ly, lz)) {
                    cacheHits++;
                    loadEvalFromCache(slot);
                    hit = true;
                }
            }

            if (!hit) {
                cacheMisses++;
                evaluateSourceEnvironment(
                        lx, ly, lz, listenerFlags, reservedFlags,
                        sx, sy, sz, sFlags, dist,
                        maxRayDist, blockAbsorption, occlusionVariation, maxOcclusion,
                        reverbAttenuationDist, underwaterFilter, nonFullOccFactor,
                        sourceRays, sourceBounces
                );
                if (!cacheDisabled && !forceRefresh) {
                    if (uniqueCount < AcousticProtocol.MAX_SOURCES) {
                        storeEvalToUnique(uniqueCount, qx, qy, qz, blockFlag);
                        cellRepSlot[slot] = uniqueCount;
                        uniqueCount++;
                    }
                    storeEvalToCache(slot, qx, qy, qz, blockFlag, worldEpoch, tickIndex, lx, ly, lz);
                }
            }

            float distMult = clamp(1.0f - Math.min(dist / (maxDist * reverbDistance), 1.0f), 0.0f, 1.0f);
            float sg0 = clamp(evSendG0 * distMult, 0.0f, 1.0f);
            float sg1 = clamp(evSendG1 * distMult, 0.0f, 1.0f);
            float sg2 = clamp(evSendG2 * distMult, 0.0f, 1.0f);
            float sg3 = clamp(evSendG3 * distMult, 0.0f, 1.0f);

            boolean allowRedirect = (reservedFlags & AcousticProtocol.ENGINE_FLAG_DISABLE_DIRECTION_EVAL) == 0
                    && (sFlags & (AcousticProtocol.SRC_FLAG_VOICECHAT | AcousticProtocol.SRC_FLAG_NO_REDIRECT)) == 0
                    && evRedirected
                    && (evOcclusion > 0.0f || (sFlags & AcousticProtocol.SRC_FLAG_REDIRECT_NON_OCCLUDED) != 0);

            float vx, vy, vz;
            int outFlags = evSourceUnderwater ? AcousticProtocol.SRC_OUT_FLAG_UNDERWATER : 0;
            if (allowRedirect && dist > 1.0e-3f) {
                smoothDirection(sid, tickIndex, evDirX, evDirY, evDirZ, slerpRate);
                vx = lx + smoothDirX * dist;
                vy = ly + smoothDirY * dist;
                vz = lz + smoothDirZ * dist;
                outFlags |= AcousticProtocol.SRC_OUT_FLAG_REDIRECTED;
            } else {
                vx = sx;
                vy = sy;
                vz = sz;
            }

            writeSourceOut(frameOutBuf, outOff, sid,
                    evDirectGain, evDirectGainHf,
                    sg0, sg1, sg2, sg3,
                    evSendC0, evSendC1, evSendC2, evSendC3,
                    vx, vy, vz, evOcclusion, evSharedAirspace, outFlags);
        }

        long elapsed = System.nanoTime() - tStart;
        int elapsedNs = (int) Math.min(elapsed, Integer.MAX_VALUE);
        writeOutHeader(frameOutBuf, AcousticProtocol.STATUS_OK, sourceCount, cacheHits, cacheMisses, elapsedNs);
    }

    private void loadEvalFromUnique(int u) {
        evDirectGain = uDirectGain[u];
        evDirectGainHf = uDirectGainHf[u];
        evSendG0 = uSendG0[u]; evSendG1 = uSendG1[u]; evSendG2 = uSendG2[u]; evSendG3 = uSendG3[u];
        evSendC0 = uSendC0[u]; evSendC1 = uSendC1[u]; evSendC2 = uSendC2[u]; evSendC3 = uSendC3[u];
        evDirX = uDirX[u]; evDirY = uDirY[u]; evDirZ = uDirZ[u];
        evOcclusion = uOcc[u];
        evSharedAirspace = uShared[u];
        evRedirected = uRedir[u];
        evSourceUnderwater = uUnderwater[u];
    }

    private void storeEvalToUnique(int u, int qx, int qy, int qz, boolean blockFlag) {
        uQx[u] = qx; uQy[u] = qy; uQz[u] = qz; uBlockFlag[u] = blockFlag;
        uDirectGain[u] = evDirectGain;
        uDirectGainHf[u] = evDirectGainHf;
        uSendG0[u] = evSendG0; uSendG1[u] = evSendG1; uSendG2[u] = evSendG2; uSendG3[u] = evSendG3;
        uSendC0[u] = evSendC0; uSendC1[u] = evSendC1; uSendC2[u] = evSendC2; uSendC3[u] = evSendC3;
        uDirX[u] = evDirX; uDirY[u] = evDirY; uDirZ[u] = evDirZ;
        uOcc[u] = evOcclusion;
        uShared[u] = evSharedAirspace;
        uRedir[u] = evRedirected;
        uUnderwater[u] = evSourceUnderwater;
    }

    private void loadEvalFromCache(int slot) {
        evDirectGain = scDirectGain[slot];
        evDirectGainHf = scDirectGainHf[slot];
        evSendG0 = scSendG0[slot]; evSendG1 = scSendG1[slot]; evSendG2 = scSendG2[slot]; evSendG3 = scSendG3[slot];
        evSendC0 = scSendC0[slot]; evSendC1 = scSendC1[slot]; evSendC2 = scSendC2[slot]; evSendC3 = scSendC3[slot];
        evDirX = scDirX[slot]; evDirY = scDirY[slot]; evDirZ = scDirZ[slot];
        evOcclusion = scOcc[slot];
        evSharedAirspace = scShared[slot];
        evRedirected = scRedir[slot];
        evSourceUnderwater = scUnderwater[slot];
    }

    private void storeEvalToCache(int slot, int qx, int qy, int qz, boolean blockFlag,
                                  long epoch, long tick, float lx, float ly, float lz) {
        scOccupied[slot] = true;
        scQx[slot] = qx; scQy[slot] = qy; scQz[slot] = qz;
        scBlockFlag[slot] = blockFlag;
        scEpoch[slot] = epoch;
        scTick[slot] = tick;
        scLx[slot] = lx; scLy[slot] = ly; scLz[slot] = lz;
        scDirectGain[slot] = evDirectGain;
        scDirectGainHf[slot] = evDirectGainHf;
        scSendG0[slot] = evSendG0; scSendG1[slot] = evSendG1; scSendG2[slot] = evSendG2; scSendG3[slot] = evSendG3;
        scSendC0[slot] = evSendC0; scSendC1[slot] = evSendC1; scSendC2[slot] = evSendC2; scSendC3[slot] = evSendC3;
        scDirX[slot] = evDirX; scDirY[slot] = evDirY; scDirZ[slot] = evDirZ;
        scOcc[slot] = evOcclusion;
        scShared[slot] = evSharedAirspace;
        scRedir[slot] = evRedirected;
        scUnderwater[slot] = evSourceUnderwater;
    }

    private boolean lookupSourceCache(int slot, int qx, int qy, int qz, boolean blockFlag,
                                      long worldEpoch, long tick, long ttlTicks,
                                      float lx, float ly, float lz) {
        if (!scOccupied[slot] || scQx[slot] != qx || scQy[slot] != qy || scQz[slot] != qz
                || scBlockFlag[slot] != blockFlag || scEpoch[slot] != worldEpoch) {
            return false;
        }
        long age = tick >= scTick[slot] ? (tick - scTick[slot]) : 0L;
        if (age > ttlTicks) {
            return false;
        }
        float ddx = lx - scLx[slot];
        float ddy = ly - scLy[slot];
        float ddz = lz - scLz[slot];
        return (ddx * ddx + ddy * ddy + ddz * ddz) <= 0.25f;
    }

    private void evaluateSourceEnvironment(
            float lx, float ly, float lz, int listenerFlags, int reservedFlags,
            float sx, float sy, float sz, int sFlags, float dist,
            float maxRayDistRaw, float blockAbsorptionRaw, float occVarRaw, float maxOccRaw,
            float revAttenDistRaw, float underwaterFilterRaw, float nonFullFactorRaw,
            int sourceRaysRaw, int sourceBouncesRaw
    ) {
        boolean permeationEnabled = (listenerFlags & AcousticProtocol.LISTENER_FLAG_PERMEATION) != 0;
        boolean reverbEnabled = (listenerFlags & AcousticProtocol.LISTENER_FLAG_REVERB) != 0;
        boolean listenerUnderwater = (listenerFlags & AcousticProtocol.LISTENER_FLAG_UNDERWATER) != 0;

        short srcVoxel = grid.getVoxel(floorClampedI32(sx), floorClampedI32(sy), floorClampedI32(sz));
        boolean sourceUnderwater = AcousticVoxel.shapeClass(srcVoxel) == AcousticVoxel.SHAPE_FLUID
                && AcousticVoxel.absorptionIdx(srcVoxel) == AcousticVoxel.MAT_WATER;
        boolean anyUnderwater = listenerUnderwater || sourceUnderwater;

        float absorptionCoeff = clamp(blockAbsorptionRaw, 0.1f, 4.0f) * 3.0f;
        float maxOcc = clamp(maxOccRaw, 1.0f, 1024.0f);
        float nonFullFactor = clamp(nonFullFactorRaw, 0.0f, 1.0f);
        float underwaterFilter = clamp(underwaterFilterRaw, 0.0f, 1.0f);

        // Step 1: 9-Ray Occlusion Variation with zero-occlusion early-out
        float occMin = 0.0f;
        if (permeationEnabled && dist > 1.0e-3f) {
            float minO = traceOcclusionSegment(sx, sy, sz, lx, ly, lz, nonFullFactor, maxOcc);
            boolean strict = (reservedFlags & AcousticProtocol.ENGINE_FLAG_STRICT_OCCLUSION) != 0;
            if (minO > 0.0f && !strict) {
                float var = clamp(occVarRaw, 0.0f, 4.0f);
                if ((sFlags & AcousticProtocol.SRC_FLAG_BLOCK_SOUND) != 0) {
                    var = Math.max(var, 0.49f);
                }
                if (var > 0.0f) {
                    outer:
                    for (int ix = 0; ix < 2; ix++) {
                        float ox = SIGN_PAIR[ix] * var;
                        for (int iy = 0; iy < 2; iy++) {
                            float oy = SIGN_PAIR[iy] * var;
                            for (int iz = 0; iz < 2; iz++) {
                                float oz = SIGN_PAIR[iz] * var;
                                float o = traceOcclusionSegment(
                                        sx + ox, sy + oy, sz + oz,
                                        lx + ox, ly + oy, lz + oz,
                                        nonFullFactor, minO);
                                if (o < minO) {
                                    minO = o;
                                    if (minO <= 0.0f) {
                                        break outer;
                                    }
                                }
                            }
                        }
                    }
                }
            }
            occMin = Math.min(minO, maxOcc);
        }

        float baseExp = (float) Math.exp(-occMin * absorptionCoeff);
        float directCutoff = baseExp;
        if (anyUnderwater) {
            directCutoff *= clamp(1.0f - underwaterFilter, 0.01f, 1.0f);
        }

        // Step 2: Per-source Fibonacci multi-bounce raytracing -> 4-band EFX reverb + shared airspace
        int numRays = reverbEnabled ? Math.max(8, Math.min(64, sourceRaysRaw)) : 0;
        int rayBounces = Math.max(1, Math.min(8, sourceBouncesRaw));
        float maxRayDist = clamp(maxRayDistRaw, 16.0f, 256.0f);
        float revAttenDist = Math.max(0.0f, revAttenDistRaw);

        float sg0 = 0f, sg1 = 0f, sg2 = 0f, sg3 = 0f;
        for (int b = 0; b < rayBounces; b++) bounceReflSum[b] = 0.0f;
        int sharedAirspaceCount = 0;

        float dirSumX = 0f, dirSumY = 0f, dirSumZ = 0f;
        int dirCount = 0;

        boolean directLos = (dist <= 1.0e-3f) || hasLineOfSight(sx, sy, sz, lx, ly, lz);

        int srcVx = floorClampedI32(sx);
        int srcVy = floorClampedI32(sy);
        int srcVz = floorClampedI32(sz);

        if (numRays > 0) {
            float rcpTotalRays = 1.0f / (numRays * (float) rayBounces);
            float maxAirspaceLen = maxRayDist * 2.0f;

            for (int i = 0; i < numRays; i++) {
                float fiN = (float) i / (float) numRays;
                float lon = GOLDEN_ANGLE_F32 * (float) i;
                float lat = (float) Math.asin(clamp(fiN * 2.0f - 1.0f, -1.0f, 1.0f));
                float cosLat = (float) Math.cos(lat);
                float rdx = cosLat * (float) Math.cos(lon);
                float rdy = cosLat * (float) Math.sin(lon);
                float rdz = (float) Math.sin(lat);

                traceFirstHitIgnoring(sx, sy, sz, rdx, rdy, rdz, maxRayDist, true, srcVx, srcVy, srcVz);
                if (!hitFound) {
                    continue;
                }

                float lastHx = hitX, lastHy = hitY, lastHz = hitZ;
                int lastVx = hitVx, lastVy = hitVy, lastVz = hitVz;
                float lastNx = hitNx, lastNy = hitNy, lastNz = hitNz;
                float lastRefl = hitReflBb;
                float totalRayDist = hitDist;

                float spx = lastHx + lastNx * 0.002f;
                float spy = lastHy + lastNy * 0.002f;
                float spz = lastHz + lastNz * 0.002f;
                if (hasLineOfSight(spx, spy, spz, lx, ly, lz)) {
                    float vx = spx - lx, vy = spy - ly, vz = spz - lz;
                    float segL = (float) Math.sqrt(vx * vx + vy * vy + vz * vz);
                    float fullL = totalRayDist + segL;
                    if (fullL > 1.0e-3f && fullL <= maxAirspaceLen) {
                        sharedAirspaceCount++;
                        if (segL > 1.0e-4f) {
                            float w = 1.0f / (fullL * fullL);
                            dirSumX += (vx / segL) * w;
                            dirSumY += (vy / segL) * w;
                            dirSumZ += (vz / segL) * w;
                            dirCount++;
                        }
                    }
                }

                for (int j = 0; j < rayBounces; j++) {
                    float dot2 = 2.0f * (rdx * lastNx + rdy * lastNy + rdz * lastNz);
                    float ndx = rdx - dot2 * lastNx;
                    float ndy = rdy - dot2 * lastNy;
                    float ndz = rdz - dot2 * lastNz;

                    float ox = lastHx + lastNx * 0.002f;
                    float oy = lastHy + lastNy * 0.002f;
                    float oz = lastHz + lastNz * 0.002f;

                    traceFirstHitIgnoring(ox, oy, oz, ndx, ndy, ndz, maxRayDist, true, lastVx, lastVy, lastVz);
                    float blockRefl = lastRefl;
                    float energyTowardsPlayer = 0.25f * (blockRefl * 0.75f + 0.25f);

                    if (!hitFound) {
                        float ex = lastHx - lx, ey = lastHy - ly, ez = lastHz - lz;
                        totalRayDist += (float) Math.sqrt(ex * ex + ey * ey + ez * ez);
                    } else {
                        bounceReflSum[j] += blockRefl;
                        totalRayDist += hitDist;

                        lastHx = hitX; lastHy = hitY; lastHz = hitZ;
                        lastVx = hitVx; lastVy = hitVy; lastVz = hitVz;
                        lastNx = hitNx; lastNy = hitNy; lastNz = hitNz;
                        lastRefl = hitReflBb;
                        rdx = ndx; rdy = ndy; rdz = ndz;

                        float bpx = lastHx + lastNx * 0.002f;
                        float bpy = lastHy + lastNy * 0.002f;
                        float bpz = lastHz + lastNz * 0.002f;
                        if (hasLineOfSight(bpx, bpy, bpz, lx, ly, lz)) {
                            float vx = bpx - lx, vy = bpy - ly, vz = bpz - lz;
                            float segL = (float) Math.sqrt(vx * vx + vy * vy + vz * vz);
                            float fullL = totalRayDist + segL;
                            if (fullL > 1.0e-3f && fullL <= maxAirspaceLen) {
                                sharedAirspaceCount++;
                                if (segL > 1.0e-4f) {
                                    float w = 1.0f / (fullL * fullL);
                                    dirSumX += (vx / segL) * w;
                                    dirSumY += (vy / segL) * w;
                                    dirSumZ += (vz / segL) * w;
                                    dirCount++;
                                }
                            }
                        }
                    }

                    if (totalRayDist >= revAttenDist) {
                        float reflectionDelay = Math.max(totalRayDist, 0.0f) * 0.12f * blockRefl;
                        float cross0 = 1.0f - clamp(Math.abs(reflectionDelay - 0.0f), 0.0f, 1.0f);
                        float cross1 = 1.0f - clamp(Math.abs(reflectionDelay - 1.0f), 0.0f, 1.0f);
                        float cross2 = 1.0f - clamp(Math.abs(reflectionDelay - 2.0f), 0.0f, 1.0f);
                        float cross3 = clamp(reflectionDelay - 2.0f, 0.0f, 1.0f);

                        sg0 += cross0 * energyTowardsPlayer * 6.4f * rcpTotalRays;
                        sg1 += cross1 * energyTowardsPlayer * 12.8f * rcpTotalRays;
                        sg2 += cross2 * energyTowardsPlayer * 12.8f * rcpTotalRays;
                        sg3 += cross3 * energyTowardsPlayer * 12.8f * rcpTotalRays;
                    }

                    if (!hitFound) {
                        break;
                    }
                }
            }

            float invRays = 1.0f / (float) numRays;
            for (int b = 0; b < rayBounces; b++) {
                bounceReflSum[b] *= invRays;
            }
        }

        // Step 3: Shared airspace cutoff blending & bounce reflectivity shaping
        float rcpTotal = numRays > 0 ? (1.0f / (numRays * (float) rayBounces)) : 0.0f;
        float sharedAirspace = sharedAirspaceCount * 64.0f * rcpTotal;
        float w0 = clamp(sharedAirspace / 20.0f, 0.0f, 1.0f);
        float w1 = clamp(sharedAirspace / 15.0f, 0.0f, 1.0f);
        float w2 = clamp(sharedAirspace / 10.0f, 0.0f, 1.0f);
        float w3 = w2;

        float sc0 = clamp(baseExp * (1.0f - w0) + w0, 0.005f, 1.0f);
        float sc1 = clamp(baseExp * (1.0f - w1) + w1, 0.005f, 1.0f);
        float sc2 = clamp(baseExp * (1.0f - w2) + w2, 0.005f, 1.0f);
        float sc3 = clamp(baseExp * (1.0f - w3) + w3, 0.005f, 1.0f);

        float avgShared = 0.25f * (w0 + w1 + w2 + w3);
        directCutoff = clamp(Math.max(directCutoff, (float) Math.sqrt(avgShared) * 0.2f), 0.005f, 1.0f);
        float directGain = clamp((float) Math.pow(directCutoff, 0.1), 0.01f, 1.0f);

        if (rayBounces > 1) {
            sg1 *= bounceReflSum[1];
        }
        if (rayBounces > 2) {
            float r2 = bounceReflSum[2];
            sg2 *= r2 * r2 * r2;
        }
        if (rayBounces > 3) {
            float r3 = bounceReflSum[3];
            float r32 = r3 * r3;
            sg3 *= r32 * r32;
        }

        sg0 = clamp(sg0, 0.0f, 1.0f) * (float) Math.pow(sc0, 0.1);
        sg1 = clamp(sg1, 0.0f, 1.0f) * (float) Math.pow(sc1, 0.1);
        sg2 = clamp(sg2 * 1.05f - 0.05f, 0.0f, 1.0f) * (float) Math.pow(sc2, 0.1);
        sg3 = clamp(sg3 * 1.05f - 0.05f, 0.0f, 1.0f) * (float) Math.pow(sc3, 0.1);

        if (anyUnderwater) {
            sc0 = clamp(sc0 * 0.4f, 0.005f, 1.0f);
            sc1 = clamp(sc1 * 0.4f, 0.005f, 1.0f);
            sc2 = clamp(sc2 * 0.4f, 0.005f, 1.0f);
            sc3 = clamp(sc3 * 0.4f, 0.005f, 1.0f);
        }

        // Step 4: Sound direction redirection
        float udx = dist > 1.0e-4f ? (sx - lx) / dist : 0.0f;
        float udy = dist > 1.0e-4f ? (sy - ly) / dist : 0.0f;
        float udz = dist > 1.0e-4f ? (sz - lz) / dist : 1.0f;

        float dirX = udx, dirY = udy, dirZ = udz;
        boolean redirected = false;

        if (dirCount > 0) {
            if (directLos) {
                dirSumX += udx;
                dirSumY += udy;
                dirSumZ += udz;
            }
            float len = (float) Math.sqrt(dirSumX * dirSumX + dirSumY * dirSumY + dirSumZ * dirSumZ);
            if (len > 1.0e-5f) {
                dirX = dirSumX / len;
                dirY = dirSumY / len;
                dirZ = dirSumZ / len;
                redirected = true;
            }
        } else if (occMin > 0.25f && dist >= 1.5f) {
            computeOutdoorPortalFallback(lx, ly, lz, sx, sy, sz, dist, nonFullFactor, maxOcc, absorptionCoeff, baseExp);
            if (portalDidBend) {
                dirX = portalDirX;
                dirY = portalDirY;
                dirZ = portalDirZ;
                redirected = true;
            }
        }

        evDirectGain = directGain;
        evDirectGainHf = directCutoff;
        evSendG0 = sg0; evSendG1 = sg1; evSendG2 = sg2; evSendG3 = sg3;
        evSendC0 = sc0; evSendC1 = sc1; evSendC2 = sc2; evSendC3 = sc3;
        evDirX = dirX; evDirY = dirY; evDirZ = dirZ;
        evOcclusion = occMin;
        evSharedAirspace = sharedAirspace;
        evRedirected = redirected;
        evSourceUnderwater = sourceUnderwater;
    }

    private void computeOutdoorPortalFallback(float lx, float ly, float lz, float sx, float sy, float sz,
                                              float dist, float nonFullFactor, float maxOcc,
                                              float absorptionCoeff, float directEnergy) {
        float udx = (sx - lx) / dist;
        float udy = (sy - ly) / dist;
        float udz = (sz - lz) / dist;

        float rx = -udz, rz = udx;
        float rlen = (float) Math.sqrt(rx * rx + rz * rz);
        if (rlen > 1.0e-4f) { rx /= rlen; rz /= rlen; } else { rx = 1.0f; rz = 0.0f; }

        float probeOffset = clamp(dist * 0.35f, 1.5f, 3.0f);
        float midX = lx + (sx - lx) * 0.5f;
        float midY = ly + (sy - ly) * 0.5f;
        float midZ = lz + (sz - lz) * 0.5f;

        portalX[0] = midX + rx * probeOffset; portalY[0] = midY; portalZ[0] = midZ + rz * probeOffset;
        portalX[1] = midX - rx * probeOffset; portalY[1] = midY; portalZ[1] = midZ - rz * probeOffset;
        portalX[2] = midX; portalY[2] = midY + Math.min(probeOffset, 2.5f); portalZ[2] = midZ;
        portalX[3] = midX; portalY[3] = midY - Math.min(probeOffset, 2.0f); portalZ[3] = midZ;

        float wx = udx * (directEnergy + 0.02f);
        float wy = udy * (directEnergy + 0.02f);
        float wz = udz * (directEnergy + 0.02f);
        boolean anyOpen = false;

        for (int p = 0; p < 4; p++) {
            float l2pX = portalX[p] - lx, l2pY = portalY[p] - ly, l2pZ = portalZ[p] - lz;
            float d1 = (float) Math.sqrt(l2pX * l2pX + l2pY * l2pY + l2pZ * l2pZ);
            if (d1 < 0.25f) continue;
            float o1 = traceOcclusionSegment(lx, ly, lz, portalX[p], portalY[p], portalZ[p], nonFullFactor, maxOcc);
            if (o1 >= maxOcc) continue;
            float o2 = traceOcclusionSegment(portalX[p], portalY[p], portalZ[p], sx, sy, sz, nonFullFactor, Math.max(0.0f, maxOcc - o1));
            float e = (float) Math.exp(-(o1 + o2) * absorptionCoeff) * 0.75f;
            if (e > directEnergy * 1.25f) anyOpen = true;
            wx += (l2pX / d1) * e;
            wy += (l2pY / d1) * e;
            wz += (l2pZ / d1) * e;
        }

        float wlen = (float) Math.sqrt(wx * wx + wy * wy + wz * wz);
        if (anyOpen && wlen > 1.0e-5f) {
            portalDirX = wx / wlen;
            portalDirY = wy / wlen;
            portalDirZ = wz / wlen;
            portalDidBend = true;
        } else {
            portalDirX = udx;
            portalDirY = udy;
            portalDirZ = udz;
            portalDidBend = false;
        }
    }

    private float traceOcclusionSegment(float ox, float oy, float oz, float tx, float ty, float tz,
                                        float nonFullFactor, float cap) {
        float ddx = tx - ox, ddy = ty - oy, ddz = tz - oz;
        float totalDist = (float) Math.sqrt(ddx * ddx + ddy * ddy + ddz * ddz);
        if (!(Float.isFinite(totalDist) && totalDist > 1.0e-4f) || cap <= 0.0f) {
            return 0.0f;
        }

        float dx = ddx / totalDist, dy = ddy / totalDist, dz = ddz / totalDist;
        float invDx = safeInv(dx), invDy = safeInv(dy), invDz = safeInv(dz);
        int stepX = dx > 0.0f ? 1 : (dx < 0.0f ? -1 : 0);
        int stepY = dy > 0.0f ? 1 : (dy < 0.0f ? -1 : 0);
        int stepZ = dz > 0.0f ? 1 : (dz < 0.0f ? -1 : 0);

        int startVx = floorClampedI32(ox);
        int startVy = floorClampedI32(oy);
        int startVz = floorClampedI32(oz);
        int vx = startVx, vy = startVy, vz = startVz;
        float t = 0.0f, acc = 0.0f;

        for (int step = 0; step < MAX_DDA_STEPS; step++) {
            if (t >= totalDist) break;
            int sx = vx >> 4, sy = vy >> 4, sz = vz >> 4;
            AcousticSection section = grid.getSection(sx, sy, sz);
            if (section == null || section.macroMask == 0L) {
                float minX = (sx << 4), minY = (sy << 4), minZ = (sz << 4);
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
            if ((section.macroMask & (1L << macroBit)) == 0L) {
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

            float fx = vx, fy = vy, fz = vz;
            float txN = stepX > 0 ? (fx + 1.0f - ox) * invDx : (stepX < 0 ? (fx - ox) * invDx : Float.POSITIVE_INFINITY);
            float tyN = stepY > 0 ? (fy + 1.0f - oy) * invDy : (stepY < 0 ? (fy - oy) * invDy : Float.POSITIVE_INFINITY);
            float tzN = stepZ > 0 ? (fz + 1.0f - oz) * invDz : (stepZ < 0 ? (fz - oz) * invDz : Float.POSITIVE_INFINITY);
            float tNext = Math.min(txN, Math.min(tyN, tzN));
            float tSegEnd = Math.min(tNext, totalDist);

            if (!(vx == startVx && vy == startVy && vz == startVz)) {
                short packed = section.getVoxelUnchecked(lx, ly, lz);
                if (packed != 0 && AcousticVoxel.isSolidOccluder(packed)) {
                    int sc = AcousticVoxel.shapeClass(packed);
                    int aIdx = AcousticVoxel.absorptionIdx(packed);
                    float baseOcc = absBb[aIdx];
                    if (baseOcc > 0.0f) {
                        float contrib = 0.0f;
                        if (sc == AcousticVoxel.SHAPE_FULL_CUBE) {
                            contrib = baseOcc * clamp(tSegEnd - t, 0.15f, 1.75f);
                        } else if (sc == AcousticVoxel.SHAPE_BOTTOM_SLAB) {
                            if (intersectAabbClipped(ox, oy, oz, invDx, invDy, invDz,
                                    fx, fx + 1.0f, fy, fy + 0.5f, fz, fz + 1.0f, t, tSegEnd)) {
                                contrib = baseOcc * nonFullFactor * clamp(aabbExit - aabbEnter, 0.15f, 1.5f);
                            }
                        } else if (sc == AcousticVoxel.SHAPE_TOP_SLAB) {
                            if (intersectAabbClipped(ox, oy, oz, invDx, invDy, invDz,
                                    fx, fx + 1.0f, fy + 0.5f, fy + 1.0f, fz, fz + 1.0f, t, tSegEnd)) {
                                contrib = baseOcc * nonFullFactor * clamp(aabbExit - aabbEnter, 0.15f, 1.5f);
                            }
                        } else if (sc == AcousticVoxel.SHAPE_THIN_PANE || sc == AcousticVoxel.SHAPE_PARTIAL) {
                            contrib = baseOcc * nonFullFactor;
                        } else if (sc == AcousticVoxel.SHAPE_FLUID) {
                            contrib = baseOcc * Math.max(tSegEnd - t, 0.0f);
                        }
                        acc += contrib;
                        if (acc >= cap) return cap;
                    }
                }
            }

            if (tNext >= totalDist) break;
            if (txN <= tyN && txN <= tzN) { vx += stepX; t = Math.max(txN, t + 1.0e-6f); }
            else if (tyN <= tzN) { vy += stepY; t = Math.max(tyN, t + 1.0e-6f); }
            else { vz += stepZ; t = Math.max(tzN, t + 1.0e-6f); }
        }
        return acc;
    }

    private boolean hasLineOfSight(float ox, float oy, float oz, float tx, float ty, float tz) {
        float ddx = tx - ox, ddy = ty - oy, ddz = tz - oz;
        float totalDist = (float) Math.sqrt(ddx * ddx + ddy * ddy + ddz * ddz);
        if (!(Float.isFinite(totalDist) && totalDist > 1.0e-3f)) return true;

        float dx = ddx / totalDist, dy = ddy / totalDist, dz = ddz / totalDist;
        float invDx = safeInv(dx), invDy = safeInv(dy), invDz = safeInv(dz);
        int stepX = dx > 0.0f ? 1 : (dx < 0.0f ? -1 : 0);
        int stepY = dy > 0.0f ? 1 : (dy < 0.0f ? -1 : 0);
        int stepZ = dz > 0.0f ? 1 : (dz < 0.0f ? -1 : 0);

        int vx = floorClampedI32(ox), vy = floorClampedI32(oy), vz = floorClampedI32(oz);
        float t = 0.0f;
        float maxT = Math.max(totalDist - 0.05f, 0.0f);

        for (int step = 0; step < MAX_DDA_STEPS; step++) {
            if (t >= maxT) return true;
            int sx = vx >> 4, sy = vy >> 4, sz = vz >> 4;
            AcousticSection section = grid.getSection(sx, sy, sz);
            if (section == null || section.macroMask == 0L) {
                float minX = (sx << 4), minY = (sy << 4), minZ = (sz << 4);
                float tExit = boxExitT(ox, oy, oz, invDx, invDy, invDz, stepX, stepY, stepZ,
                        minX, minX + 16.0f, minY, minY + 16.0f, minZ, minZ + 16.0f);
                t = Math.max(tExit + EPS_STEP, t + EPS_STEP);
                if (t >= maxT) return true;
                vx = floorClampedI32(ox + dx * t);
                vy = floorClampedI32(oy + dy * t);
                vz = floorClampedI32(oz + dz * t);
                continue;
            }

            int lx = vx & 15, ly = vy & 15, lz = vz & 15;
            int mx = lx >> 2, my = ly >> 2, mz = lz >> 2;
            int macroBit = (my << 4) | (mz << 2) | mx;
            if ((section.macroMask & (1L << macroBit)) == 0L) {
                float minX = (sx << 4) + (mx << 2);
                float minY = (sy << 4) + (my << 2);
                float minZ = (sz << 4) + (mz << 2);
                float tExit = boxExitT(ox, oy, oz, invDx, invDy, invDz, stepX, stepY, stepZ,
                        minX, minX + 4.0f, minY, minY + 4.0f, minZ, minZ + 4.0f);
                t = Math.max(tExit + EPS_STEP, t + EPS_STEP);
                if (t >= maxT) return true;
                vx = floorClampedI32(ox + dx * t);
                vy = floorClampedI32(oy + dy * t);
                vz = floorClampedI32(oz + dz * t);
                continue;
            }

            float fx = vx, fy = vy, fz = vz;
            float txN = stepX > 0 ? (fx + 1.0f - ox) * invDx : (stepX < 0 ? (fx - ox) * invDx : Float.POSITIVE_INFINITY);
            float tyN = stepY > 0 ? (fy + 1.0f - oy) * invDy : (stepY < 0 ? (fy - oy) * invDy : Float.POSITIVE_INFINITY);
            float tzN = stepZ > 0 ? (fz + 1.0f - oz) * invDz : (stepZ < 0 ? (fz - oz) * invDz : Float.POSITIVE_INFINITY);
            float tNext = Math.min(txN, Math.min(tyN, tzN));
            float tSegEnd = Math.min(tNext, maxT);

            short packed = section.getVoxelUnchecked(lx, ly, lz);
            if (packed != 0 && AcousticVoxel.isSolidOccluder(packed)) {
                int sc = AcousticVoxel.shapeClass(packed);
                if (sc == AcousticVoxel.SHAPE_FULL_CUBE || sc == AcousticVoxel.SHAPE_THIN_PANE
                        || sc == AcousticVoxel.SHAPE_PARTIAL) {
                    return false;
                } else if (sc == AcousticVoxel.SHAPE_BOTTOM_SLAB) {
                    if (intersectAabbClipped(ox, oy, oz, invDx, invDy, invDz,
                            fx, fx + 1.0f, fy, fy + 0.5f, fz, fz + 1.0f, t, tSegEnd)) {
                        return false;
                    }
                } else if (sc == AcousticVoxel.SHAPE_TOP_SLAB) {
                    if (intersectAabbClipped(ox, oy, oz, invDx, invDy, invDz,
                            fx, fx + 1.0f, fy + 0.5f, fy + 1.0f, fz, fz + 1.0f, t, tSegEnd)) {
                        return false;
                    }
                }
            }

            if (tNext >= maxT) return true;
            if (txN <= tyN && txN <= tzN) { vx += stepX; t = Math.max(txN, t + 1.0e-6f); }
            else if (tyN <= tzN) { vy += stepY; t = Math.max(tyN, t + 1.0e-6f); }
            else { vz += stepZ; t = Math.max(tzN, t + 1.0e-6f); }
        }
        return true;
    }

    private void computeListenerReverb(
            float lx, float ly, float lz, int listenerFlags, int reservedFlags,
            long tickIndex, long rngSeed,
            float maxRayDistRaw, int raysPerTickRaw, int maxBouncesRaw,
            float emaAlphaRaw, float globalReverbIntensityRaw,
            float soundSpeedRaw, float rt60SabineRaw
    ) {
        if ((listenerFlags & AcousticProtocol.LISTENER_FLAG_REVERB) == 0) {
            resetReverbScratch();
            return;
        }
        boolean underwater = (listenerFlags & AcousticProtocol.LISTENER_FLAG_UNDERWATER) != 0;
        boolean resetEma = (listenerFlags & AcousticProtocol.LISTENER_FLAG_RESET_EMA) != 0;
        boolean disableAmort = (reservedFlags & AcousticProtocol.ENGINE_FLAG_DISABLE_AMORTIZATION) != 0;

        int raysPerTick = Math.max(4, Math.min(2048, raysPerTickRaw));
        float maxRayDist = clamp(maxRayDistRaw, 8.0f, 256.0f);
        int maxBounces = Math.max(0, Math.min(16, maxBouncesRaw));
        float bounceRetain = 0.85f;
        float soundSpeed = clamp(soundSpeedRaw, 100.0f, 1500.0f);

        smpPathDistSum = 0.0f;
        smpPathCount = 0;
        smpHitCount = 0;
        smpSkyCount = 0;
        smpAbsorptionSum = 0.0f;
        smpAbsorptionWeightSum = 0.0f;
        smpEarlyEnergy = 0.0f;
        smpLateEnergy = 0.0f;

        float earlyDistCutoff = 0.05f * soundSpeed;
        for (int i = 0; i < raysPerTick; i += 4) {
            int activeMask = 0;
            for (int lane = 0; lane < 4; lane++) {
                if (i + lane < raysPerTick) {
                    qmcFibonacciDirection(i + lane, raysPerTick, tickIndex, rngSeed);
                    bOx[lane] = lx; bOy[lane] = ly; bOz[lane] = lz;
                    bDx[lane] = qmcDirX; bDy[lane] = qmcDirY; bDz[lane] = qmcDirZ;
                    bEnergy[lane] = 1.0f;
                    bTotalDist[lane] = 0.0f;
                    activeMask |= (1 << lane);
                } else {
                    bEnergy[lane] = 0.0f;
                }
            }

            for (int bounce = 0; bounce <= maxBounces && activeMask != 0; bounce++) {
                int nextMask = 0;
                for (int lane = 0; lane < 4; lane++) {
                    int bit = 1 << lane;
                    if ((activeMask & bit) == 0) continue;
                    traceFirstHit(bOx[lane], bOy[lane], bOz[lane], bDx[lane], bDy[lane], bDz[lane], maxRayDist);
                    if (hitFound) {
                        smpHitCount++;
                        smpPathDistSum += hitDist;
                        smpPathCount++;
                        float newTotal = bTotalDist[lane] + hitDist;
                        bTotalDist[lane] = newTotal;

                        float distW = 1.0f / Math.max(hitDist, 1.0f);
                        float normAbs = clamp(1.0f - hitReflBb, 0.02f, 0.95f);
                        smpAbsorptionSum += normAbs * distW;
                        smpAbsorptionWeightSum += distW;

                        float newEnergy = bEnergy[lane] * bounceRetain * clamp(hitReflBb, 0.05f, 0.98f);
                        bEnergy[lane] = newEnergy;
                        if (newTotal < earlyDistCutoff) smpEarlyEnergy += newEnergy;
                        else smpLateEnergy += newEnergy;

                        if (newEnergy >= 0.02f && bounce < maxBounces) {
                            bHx[lane] = hitX; bHy[lane] = hitY; bHz[lane] = hitZ;
                            bNx[lane] = hitNx; bNy[lane] = hitNy; bNz[lane] = hitNz;
                            nextMask |= bit;
                        }
                    } else {
                        smpSkyCount++;
                    }
                }
                if (nextMask == 0) break;
                for (int lane = 0; lane < 4; lane++) {
                    if ((nextMask & (1 << lane)) == 0) continue;
                    float dot2 = 2.0f * (bDx[lane] * bNx[lane] + bDy[lane] * bNy[lane] + bDz[lane] * bNz[lane]);
                    float rdx = bDx[lane] - dot2 * bNx[lane];
                    float rdy = bDy[lane] - dot2 * bNy[lane];
                    float rdz = bDz[lane] - dot2 * bNz[lane];
                    float rlen = Math.max((float) Math.sqrt(rdx * rdx + rdy * rdy + rdz * rdz), 1.0e-6f);
                    bDx[lane] = rdx / rlen;
                    bDy[lane] = rdy / rlen;
                    bDz[lane] = rdz / rlen;
                    bOx[lane] = bHx[lane] + bNx[lane] * 0.02f;
                    bOy[lane] = bHy[lane] + bNy[lane] * 0.02f;
                    bOz[lane] = bHz[lane] + bNz[lane] * 0.02f;
                }
                activeMask = nextMask;
            }
        }

        float totalRays = Math.max(1, smpHitCount + smpSkyCount);
        float instSkyRatio = clamp(smpSkyCount / totalRays, 0.0f, 1.0f);
        float instMfp = smpPathCount > 0
                ? clamp(smpPathDistSum / smpPathCount, 0.5f, Math.max(maxRayDistRaw, 16.0f))
                : Math.max(maxRayDistRaw, 16.0f);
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
            float mdx = lx - emaLastLx, mdy = ly - emaLastLy, mdz = lz - emaLastLz;
            float moveDist = (float) Math.sqrt(mdx * mdx + mdy * mdy + mdz * mdz);
            float base = clamp(emaAlphaRaw, 0.05f, 1.0f);
            alpha = clamp(base + moveDist * 0.35f, base, 0.90f);
        }

        emaMeanFreePath = lerp(emaMeanFreePath, instMfp, alpha);
        emaSkyRatio = lerp(emaSkyRatio, instSkyRatio, alpha);
        emaAvgAbsorption = lerp(emaAvgAbsorption, instAbs, alpha);
        emaEarlyRatio = lerp(emaEarlyRatio, instEarlyRatio, alpha);
        emaLateStrength = lerp(emaLateStrength, instLateStrength, alpha);
        emaLastLx = lx; emaLastLy = ly; emaLastLz = lz;
        emaInitialized = true;

        float sky = clamp(emaSkyRatio, 0.0f, 1.0f);
        float mfp = clamp(emaMeanFreePath, 0.5f, 200.0f);
        float abs = clamp(emaAvgAbsorption, 0.02f, 0.95f);
        float sabine = clamp(rt60SabineRaw, 0.05f, 0.5f);

        boolean isIndoors = sky < 0.35f;
        float rawEnc = isIndoors ? (1.0f - sky) : (1.0f - sky) * 0.25f;
        float enclosure = underwater ? clamp(Math.max(rawEnc, 0.75f), 0.0f, 1.0f) : clamp(rawEnc, 0.0f, 1.0f);
        float openness = 1.0f - enclosure;

        float roomRadius = clamp(mfp * 0.75f, 1.0f, 100.0f);
        float eyringDenom = Math.max((float) -Math.log(Math.max(1.0f - abs, 0.05f)), 0.05f);
        float rawRt60 = clamp(sabine * mfp / eyringDenom, 0.1f, 8.0f);
        float roomSizeScale = roomRadius < 1.5f ? 0.15f : (roomRadius < 4.0f ? 0.40f : (roomRadius < 12.0f ? 0.75f : 1.0f));

        revDecayTime = underwater ? clamp(rawRt60 * 0.65f, 0.15f, 2.5f)
                : clamp(rawRt60 * enclosure * (0.4f + 0.6f * roomSizeScale), 0.1f, 8.0f);
        float airAbs = clamp(1.0f - mfp * 0.003f, 0.1f, 1.0f);
        revDecayHfRatio = underwater ? 0.18f : clamp((1.0f - abs * 0.85f) * airAbs * (0.35f + 0.65f * enclosure), 0.1f, 2.0f);
        revDecayLfRatio = clamp(revDecayHfRatio * 1.2f, 0.1f, 2.0f);
        revReflectionsDelay = clamp(roomRadius / soundSpeed, 0.001f, 0.1f);
        revLateReverbDelay = clamp(revReflectionsDelay * 1.5f + mfp / soundSpeed, 0.005f, 0.1f);

        float intensity = clamp(globalReverbIntensityRaw, 0.0f, 10.0f);
        revReflectionsGain = clamp(emaEarlyRatio * enclosure * roomSizeScale * intensity * 0.65f, 0.0f, 3.0f);
        revLateReverbGain = clamp((0.25f + emaLateStrength) * enclosure * roomSizeScale * intensity * 0.85f, 0.0f, 10.0f);
        revGain = clamp(enclosure * roomSizeScale * (0.12f + 0.42f * (1.0f - sky)) * intensity * 0.5f, 0.0f, 1.0f);
        revGainHf = underwater ? 0.15f : clamp((1.0f - abs * 0.75f) * airAbs * (0.25f + 0.75f * enclosure), 0.1f, 1.0f);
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
        double step = (double) (tickIndex & 0xFFFFFFFFL);
        double uRot = (seedU + step * R2_A1) - Math.floor(seedU + step * R2_A1);
        double vJit = (seedV + step * R2_A2) - Math.floor(seedV + step * R2_A2);

        double yIdx = clampD((double) i + 0.5 + (vJit - 0.5) * 0.5, 0.01, nF - 0.01);
        double cosPhi = clampD(1.0 - 2.0 * yIdx / nF, -1.0, 1.0);
        double sinPhi = Math.sqrt(Math.max(0.0, 1.0 - cosPhi * cosPhi));
        double theta = 2.0 * Math.PI * (((double) i) / GOLDEN_RATIO + uRot);

        float x = (float) (sinPhi * Math.cos(theta));
        float y = (float) cosPhi;
        float z = (float) (sinPhi * Math.sin(theta));
        float len = Math.max((float) Math.sqrt(x * x + y * y + z * z), 1.0e-6f);
        qmcDirX = x / len; qmcDirY = y / len; qmcDirZ = z / len;
    }

    private void smoothDirection(long sourceId, long tick, float tx, float ty, float tz, float slerpRate) {
        if (sourceId == 0L || slerpRate >= 0.999f) {
            smoothDirX = tx; smoothDirY = ty; smoothDirZ = tz;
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
                float rx = px * w0 + tx * w1, ry = py * w0 + ty * w1, rz = pz * w0 + tz * w1;
                float len = Math.max((float) Math.sqrt(rx * rx + ry * ry + rz * rz), 1.0e-6f);
                nx = rx / len; ny = ry / len; nz = rz / len;
            }
        }
        dsOccupied[slot] = true;
        dsSourceId[slot] = sourceId;
        dsLastTick[slot] = tick;
        dsDirX[slot] = nx; dsDirY[slot] = ny; dsDirZ[slot] = nz;
        smoothDirX = nx; smoothDirY = ny; smoothDirZ = nz;
    }

    private void traceFirstHit(float ox, float oy, float oz, float dx, float dy, float dz, float maxDist) {
        traceFirstHitIgnoring(ox, oy, oz, dx, dy, dz, maxDist, false, 0, 0, 0);
    }

    private void traceFirstHitIgnoring(float ox, float oy, float oz, float dx, float dy, float dz, float maxDist,
                                       boolean hasIgnore, int ignoreVx, int ignoreVy, int ignoreVz) {
        hitFound = false;
        hitDist = maxDist;
        hitX = ox + dx * maxDist; hitY = oy + dy * maxDist; hitZ = oz + dz * maxDist;
        hitVx = 0; hitVy = 0; hitVz = 0;
        hitNx = 0.0f; hitNy = 0.0f; hitNz = 0.0f; hitReflBb = 0.0f;
        if (!(Float.isFinite(maxDist) && maxDist > 1.0e-4f)) return;

        float invDx = safeInv(dx), invDy = safeInv(dy), invDz = safeInv(dz);
        int stepX = dx > 0.0f ? 1 : (dx < 0.0f ? -1 : 0);
        int stepY = dy > 0.0f ? 1 : (dy < 0.0f ? -1 : 0);
        int stepZ = dz > 0.0f ? 1 : (dz < 0.0f ? -1 : 0);

        int vx = floorClampedI32(ox), vy = floorClampedI32(oy), vz = floorClampedI32(oz);
        float t = 0.0f;
        float entryNx = -dx, entryNy = -dy, entryNz = -dz;

        for (int step = 0; step < MAX_DDA_STEPS; step++) {
            if (t >= maxDist) break;
            int sx = vx >> 4, sy = vy >> 4, sz = vz >> 4;
            AcousticSection section = grid.getSection(sx, sy, sz);
            if (section == null || section.macroMask == 0L) {
                float minX = (sx << 4), minY = (sy << 4), minZ = (sz << 4);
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
            if ((section.macroMask & (1L << macroBit)) == 0L) {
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

            float fx = vx, fy = vy, fz = vz;
            float tx = stepX > 0 ? (fx + 1.0f - ox) * invDx : (stepX < 0 ? (fx - ox) * invDx : Float.POSITIVE_INFINITY);
            float ty = stepY > 0 ? (fy + 1.0f - oy) * invDy : (stepY < 0 ? (fy - oy) * invDy : Float.POSITIVE_INFINITY);
            float tz = stepZ > 0 ? (fz + 1.0f - oz) * invDz : (stepZ < 0 ? (fz - oz) * invDz : Float.POSITIVE_INFINITY);
            float tNext = Math.min(tx, Math.min(ty, tz));
            float tSegEnd = Math.min(tNext, maxDist);

            short packed = (hasIgnore && vx == ignoreVx && vy == ignoreVy && vz == ignoreVz)
                    ? 0
                    : section.getVoxelUnchecked(lx, ly, lz);
            if (packed != 0 && AcousticVoxel.isReflective(packed)) {
                int sc = AcousticVoxel.shapeClass(packed);
                int rIdx = AcousticVoxel.reflectivityIdx(packed);
                if (sc == AcousticVoxel.SHAPE_BOTTOM_SLAB) {
                    if (intersectAabbClipped(ox, oy, oz, invDx, invDy, invDz,
                            fx, fx + 1.0f, fy, fy + 0.5f, fz, fz + 1.0f, t, tSegEnd)) {
                        hitFound = true; hitDist = aabbEnter;
                        hitX = ox + dx * aabbEnter; hitY = oy + dy * aabbEnter; hitZ = oz + dz * aabbEnter;
                        hitVx = vx; hitVy = vy; hitVz = vz;
                        boolean zeroN = (aabbNx == 0.0f && aabbNy == 0.0f && aabbNz == 0.0f);
                        hitNx = zeroN ? entryNx : aabbNx; hitNy = zeroN ? entryNy : aabbNy; hitNz = zeroN ? entryNz : aabbNz;
                        hitReflBb = reflBb[rIdx];
                        return;
                    }
                } else if (sc == AcousticVoxel.SHAPE_TOP_SLAB) {
                    if (intersectAabbClipped(ox, oy, oz, invDx, invDy, invDz,
                            fx, fx + 1.0f, fy + 0.5f, fy + 1.0f, fz, fz + 1.0f, t, tSegEnd)) {
                        hitFound = true; hitDist = aabbEnter;
                        hitX = ox + dx * aabbEnter; hitY = oy + dy * aabbEnter; hitZ = oz + dz * aabbEnter;
                        hitVx = vx; hitVy = vy; hitVz = vz;
                        boolean zeroN = (aabbNx == 0.0f && aabbNy == 0.0f && aabbNz == 0.0f);
                        hitNx = zeroN ? entryNx : aabbNx; hitNy = zeroN ? entryNy : aabbNy; hitNz = zeroN ? entryNz : aabbNz;
                        hitReflBb = reflBb[rIdx];
                        return;
                    }
                } else if (sc != AcousticVoxel.SHAPE_FLUID) {
                    hitFound = true; hitDist = t;
                    hitX = ox + dx * t; hitY = oy + dy * t; hitZ = oz + dz * t;
                    hitVx = vx; hitVy = vy; hitVz = vz;
                    hitNx = entryNx; hitNy = entryNy; hitNz = entryNz;
                    hitReflBb = reflBb[rIdx];
                    return;
                }
            }

            if (tNext >= maxDist) break;
            if (tx <= ty && tx <= tz) { vx += stepX; entryNx = -stepX; entryNy = 0f; entryNz = 0f; t = Math.max(tx, t + 1.0e-6f); }
            else if (ty <= tz) { vy += stepY; entryNx = 0f; entryNy = -stepY; entryNz = 0f; t = Math.max(ty, t + 1.0e-6f); }
            else { vz += stepZ; entryNx = 0f; entryNy = 0f; entryNz = -stepZ; t = Math.max(tz, t + 1.0e-6f); }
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
        if (tx <= ty && tx <= tz) { boxExitT = tx; boxExitNx = -stepX; boxExitNy = 0f; boxExitNz = 0f; }
        else if (ty <= tz) { boxExitT = ty; boxExitNx = 0f; boxExitNy = -stepY; boxExitNz = 0f; }
        else { boxExitT = tz; boxExitNx = 0f; boxExitNy = 0f; boxExitNz = -stepZ; }
    }

    private boolean intersectAabbClipped(float ox, float oy, float oz, float invDx, float invDy, float invDz,
                                         float minX, float maxX, float minY, float maxY, float minZ, float maxZ,
                                         float tMinClip, float tMaxClip) {
        float tEnter = tMinClip, tExit = tMaxClip;
        float nx = 0f, ny = 0f, nz = 0f;

        if (Float.isFinite(invDx)) {
            float t1 = (minX - ox) * invDx, t2 = (maxX - ox) * invDx;
            float tmin = Math.min(t1, t2), tmax = Math.max(t1, t2), fn = t1 <= t2 ? -1.0f : 1.0f;
            if (tmin > tEnter) { tEnter = tmin; nx = fn; ny = 0f; nz = 0f; }
            if (tmax < tExit) tExit = tmax;
            if (tEnter > tExit) return false;
        } else if (ox < minX || ox > maxX) return false;

        if (Float.isFinite(invDy)) {
            float t1 = (minY - oy) * invDy, t2 = (maxY - oy) * invDy;
            float tmin = Math.min(t1, t2), tmax = Math.max(t1, t2), fn = t1 <= t2 ? -1.0f : 1.0f;
            if (tmin > tEnter) { tEnter = tmin; nx = 0f; ny = fn; nz = 0f; }
            if (tmax < tExit) tExit = tmax;
            if (tEnter > tExit) return false;
        } else if (oy < minY || oy > maxY) return false;

        if (Float.isFinite(invDz)) {
            float t1 = (minZ - oz) * invDz, t2 = (maxZ - oz) * invDz;
            float tmin = Math.min(t1, t2), tmax = Math.max(t1, t2), fn = t1 <= t2 ? -1.0f : 1.0f;
            if (tmin > tEnter) { tEnter = tmin; nx = 0f; ny = 0f; nz = fn; }
            if (tmax < tExit) tExit = tmax;
            if (tEnter > tExit) return false;
        } else if (oz < minZ || oz > maxZ) return false;

        if (tExit > tEnter) {
            aabbEnter = tEnter; aabbExit = tExit; aabbNx = nx; aabbNy = ny; aabbNz = nz;
            return true;
        }
        return false;
    }

    private void resetReverbScratch() {
        revDecayTime = 0f; revDecayHfRatio = 0f; revDecayLfRatio = 0f; revDensity = 0f; revDiffusion = 0f;
        revGain = 0f; revGainHf = 0f; revGainLf = 0f; revReflectionsGain = 0f; revReflectionsDelay = 0f;
        revLateReverbGain = 0f; revLateReverbDelay = 0f; revAirAbsorptionGainHf = 0f; revRoomRolloffFactor = 0f;
        revEchoTime = 0f; revEchoDepth = 0f; revModulationTime = 0f; revModulationDepth = 0f;
        revHfReference = 0f; revLfReference = 0f; revSkyRatio = 0f; revMeanFreePath = 0f; revAvgAbsorption = 0f;
        revListenerEnclosure = 0f;
    }

    private static void writeSourceOut(ByteBuffer out, int off, long sid,
                                       float directGain, float directGainHf,
                                       float sg0, float sg1, float sg2, float sg3,
                                       float sc0, float sc1, float sc2, float sc3,
                                       float vx, float vy, float vz,
                                       float occ, float shared, int flagsOut) {
        out.putLong(off + AcousticProtocol.SRC_OUT_ID, sid);
        out.putFloat(off + AcousticProtocol.SRC_OUT_DIRECT_GAIN, directGain);
        out.putFloat(off + AcousticProtocol.SRC_OUT_DIRECT_GAIN_HF, directGainHf);
        out.putFloat(off + AcousticProtocol.SRC_OUT_SEND_GAIN_0, sg0);
        out.putFloat(off + AcousticProtocol.SRC_OUT_SEND_GAIN_1, sg1);
        out.putFloat(off + AcousticProtocol.SRC_OUT_SEND_GAIN_2, sg2);
        out.putFloat(off + AcousticProtocol.SRC_OUT_SEND_GAIN_3, sg3);
        out.putFloat(off + AcousticProtocol.SRC_OUT_SEND_CUTOFF_0, sc0);
        out.putFloat(off + AcousticProtocol.SRC_OUT_SEND_CUTOFF_1, sc1);
        out.putFloat(off + AcousticProtocol.SRC_OUT_SEND_CUTOFF_2, sc2);
        out.putFloat(off + AcousticProtocol.SRC_OUT_SEND_CUTOFF_3, sc3);
        out.putFloat(off + AcousticProtocol.SRC_OUT_VIRTUAL_X, vx);
        out.putFloat(off + AcousticProtocol.SRC_OUT_VIRTUAL_Y, vy);
        out.putFloat(off + AcousticProtocol.SRC_OUT_VIRTUAL_Z, vz);
        out.putFloat(off + AcousticProtocol.SRC_OUT_OCCLUSION, occ);
        out.putFloat(off + AcousticProtocol.SRC_OUT_SHARED_AIRSPACE, shared);
        out.putInt(off + AcousticProtocol.SRC_OUT_FLAGS, flagsOut);
    }

    private void writeOutHeader(ByteBuffer out, int statusCode, int processedSources,
                                int cacheHits, int cacheMisses, int elapsedNs) {
        out.putInt(AcousticProtocol.OUT_ABI_VERSION, AcousticProtocol.ABI_VERSION);
        out.putInt(AcousticProtocol.OUT_STATUS_CODE, statusCode);
        out.putInt(AcousticProtocol.OUT_PROCESSED_SOURCES, processedSources);
        out.putInt(AcousticProtocol.OUT_LOADED_SECTIONS, grid.getLoadedSections());
        out.putInt(AcousticProtocol.OUT_CACHE_HITS, cacheHits);
        out.putInt(AcousticProtocol.OUT_CACHE_MISSES, cacheMisses);
        out.putInt(AcousticProtocol.OUT_SIMD_TIER, AcousticProtocol.SIMD_JAVA_FALLBACK);
        out.putInt(AcousticProtocol.OUT_LAST_TICK_NANOS, elapsedNs);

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
