package com.redsmods.sound_physics_perfected.acoustic.mc;

import com.redsmods.sound_physics_perfected.SoundPhysicsPerfected;
import com.redsmods.sound_physics_perfected.acoustic.core.*;
import com.redsmods.sound_physics_perfected.config.AcousticBackendMode;
import com.redsmods.sound_physics_perfected.config.Config;

import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

/**
 * Lock-free asynchronous acoustic pipeline running on ONE dedicated audio-raytrace worker thread.
 *
 * Threading invariants:
 * - Client thread ONLY pushes chunk/block deltas via ClientWorldBridge -> WorldSyncQueue and writes
 *   active source descriptors into a double-buffered ClientInputFrame (0 allocations per tick).
 * - Dedicated worker thread exclusively owns the AcousticEngine + DirectByteBuffers (frameInBuf/frameOutBuf),
 *   drains WorldSyncQueue in batches, calls engine.tickFrame(...) once per frame, and publishes the result
 *   by swapping a double-buffered AcousticFrameSnapshot via AtomicReference.
 * - Worker thread NEVER touches ClientLevel or BlockState.
 */
public final class AcousticPipeline {
    private static final AcousticPipeline INSTANCE = new AcousticPipeline();

    public static final class ClientInputFrame {
        public long tickIndex;
        public float listenerX, listenerY, listenerZ;
        public float lookX, lookY, lookZ;
        public int listenerFlags;
        public float maxRayDist;
        public int raysPerTick;
        public int maxBounces;
        public float bounceEnergyRetain;
        public float permeationAbsorption;
        public float maxBlocksPermeated;
        public float emaAlpha;
        public float cacheTtlTicks;
        public float localProbeTtlTicks;
        public float globalReverbIntensity;
        public float indoorBias;
        public float outdoorBias;
        public float airAbsorptionRate;
        public float soundSpeed;
        public float rt60SabineConstant;
        public float maxOverallGain;
        public float sendFilterHfReduction;
        public float directionSlerpRate;
        public int reservedFlags;

        public int sourceCount;
        public final long[] sourceIds = new long[AcousticProtocol.MAX_SOURCES];
        public final float[] srcX = new float[AcousticProtocol.MAX_SOURCES];
        public final float[] srcY = new float[AcousticProtocol.MAX_SOURCES];
        public final float[] srcZ = new float[AcousticProtocol.MAX_SOURCES];
        public final float[] srcMaxDist = new float[AcousticProtocol.MAX_SOURCES];
        public final int[] srcFlags = new int[AcousticProtocol.MAX_SOURCES];

        public void resetSources() {
            sourceCount = 0;
        }

        public boolean addSource(long id, float x, float y, float z, float maxDist, int flags) {
            if (sourceCount >= AcousticProtocol.MAX_SOURCES) return false;
            int i = sourceCount++;
            sourceIds[i] = id;
            srcX[i] = x;
            srcY[i] = y;
            srcZ[i] = z;
            srcMaxDist[i] = maxDist;
            srcFlags[i] = flags;
            return true;
        }
    }

    public static final class ExternalSource {
        public final long sourceId;
        public volatile float x, y, z, maxDist;
        public volatile long lastSeenTick;

        ExternalSource(long sourceId) {
            this.sourceId = sourceId;
        }
    }

    // Double-buffered input (client writes back slot, swaps into pendingInput)
    private final ClientInputFrame[] inputSlots = { new ClientInputFrame(), new ClientInputFrame() };
    private int clientInputWriteIdx = 0;
    private final AtomicReference<ClientInputFrame> pendingInput = new AtomicReference<>(null);

    // Double-buffered output (worker writes back slot, swaps into publishedOutput)
    private final AcousticFrameSnapshot[] outputSlots = { new AcousticFrameSnapshot(), new AcousticFrameSnapshot() };
    private int workerOutputWriteIdx = 0;
    private final AtomicReference<AcousticFrameSnapshot> publishedOutput = new AtomicReference<>(outputSlots[0]);

    // External (e.g. Simple Voice Chat) sources tracked without blocking
    private final ConcurrentHashMap<Long, ExternalSource> externalSources = new ConcurrentHashMap<>();
    private final AtomicLong tickCounter = new AtomicLong(0L);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean reloadRequested = new AtomicBoolean(false);
    private volatile AcousticBackendMode activeConfigMode = null;
    private volatile Thread workerThread = null;
    private volatile String activeBackendLabel = "Starting...";

    // Worker-owned off-heap buffers (never touched by client/OpenAL threads)
    private final ByteBuffer materialLutBuf = AcousticProtocol.allocateDirectLE(AcousticProtocol.MATERIAL_LUT_BYTES);
    private final ByteBuffer frameInBuf = AcousticProtocol.allocateDirectLE(AcousticProtocol.frameInBytes(AcousticProtocol.MAX_SOURCES));
    private final ByteBuffer frameOutBuf = AcousticProtocol.allocateDirectLE(AcousticProtocol.frameOutBytes(AcousticProtocol.MAX_SOURCES));

    private AcousticPipeline() {
        AcousticVoxel.fillDefaultMaterialLut(materialLutBuf);
    }

    public static AcousticPipeline getInstance() {
        return INSTANCE;
    }

    public void ensureStarted() {
        if (running.compareAndSet(false, true)) {
            Thread t = new Thread(this::workerLoop, "spp-acoustic-worker");
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY);
            this.workerThread = t;
            t.start();
        }
    }

    public ClientInputFrame acquireClientInputBuffer() {
        ClientInputFrame frame = inputSlots[clientInputWriteIdx];
        frame.resetSources();
        return frame;
    }

    public long nextTickIndex() {
        return tickCounter.incrementAndGet();
    }

    public void submitClientInputFrame(ClientInputFrame frame) {
        ensureStarted();
        // Append active external sources (Simple Voice Chat) if slots remain
        long nowTick = frame.tickIndex;
        if (!externalSources.isEmpty()) {
            for (ExternalSource ext : externalSources.values()) {
                if (nowTick - ext.lastSeenTick > 40L) {
                    externalSources.remove(ext.sourceId);
                    continue;
                }
                frame.addSource(ext.sourceId, ext.x, ext.y, ext.z, ext.maxDist, AcousticProtocol.SRC_FLAG_VOICECHAT);
            }
        }
        pendingInput.set(frame);
        clientInputWriteIdx ^= 1;
        Thread t = workerThread;
        if (t != null) {
            LockSupport.unpark(t);
        }
    }

    public void upsertExternalSource(long sourceId, float x, float y, float z, float maxDist) {
        ExternalSource ext = externalSources.computeIfAbsent(sourceId, ExternalSource::new);
        ext.x = x;
        ext.y = y;
        ext.z = z;
        ext.maxDist = maxDist;
        ext.lastSeenTick = tickCounter.get();
    }

    public AcousticFrameSnapshot getLatestSnapshot() {
        return publishedOutput.get();
    }

    public void requestBackendReload() {
        reloadRequested.set(true);
        Thread t = workerThread;
        if (t != null) {
            LockSupport.unpark(t);
        }
    }

    public String getActiveBackendLabel() {
        return activeBackendLabel;
    }

    public String formatF3Line() {
        AcousticFrameSnapshot snap = publishedOutput.get();
        if (snap == null || !snap.valid) {
            return "[USP] Backend: " + activeBackendLabel + " (warming up)";
        }
        float tickUs = snap.lastTickNanos / 1000.0f;
        return String.format(Locale.ROOT,
                "[USP] %s | %.1f us | Sec: %d | Cache: %.1f%% (%d/%d) | Src: %d | Enc: %.0f%%",
                snap.backendName,
                tickUs,
                snap.loadedSections,
                snap.cacheHitRatePercent(),
                snap.cacheHits,
                snap.cacheHits + snap.cacheMisses,
                snap.processedSources,
                snap.listenerEnclosure * 100.0f);
    }

    public String formatDetailedStatus() {
        AcousticFrameSnapshot snap = publishedOutput.get();
        if (snap == null || !snap.valid) {
            return "Unbound Sound Physics | Backend: " + activeBackendLabel + " | No frames processed yet.";
        }
        float tickUs = snap.lastTickNanos / 1000.0f;
        return String.format(Locale.ROOT,
                "Unbound Sound Physics: %s (tier=%d) | Tick: %.1f us | Sections: %d | Cache hit: %.1f%% (%d hits, %d misses) | Sources: %d | RT60: %.2fs | Sky: %.0f%% | MFP: %.1fm",
                snap.backendName,
                snap.simdTier,
                tickUs,
                snap.loadedSections,
                snap.cacheHitRatePercent(),
                snap.cacheHits,
                snap.cacheMisses,
                snap.processedSources,
                snap.decayTime,
                snap.skyRatio * 100.0f,
                snap.meanFreePath);
    }

    public void shutdown() {
        running.set(false);
        Thread t = workerThread;
        if (t != null) {
            LockSupport.unpark(t);
            try {
                t.join(2000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            workerThread = null;
        }
    }

    private void workerLoop() {
        AcousticEngine engine = null;
        try {
            engine = createConfiguredEngine();
            while (running.get()) {
                Config cfg = Config.getInstance();
                AcousticBackendMode desired = cfg != null && cfg.acousticBackend != null
                        ? cfg.acousticBackend
                        : AcousticBackendMode.AUTO;
                if (reloadRequested.getAndSet(false) || desired != activeConfigMode) {
                    if (engine != null) {
                        engine.close();
                    }
                    engine = createConfiguredEngine();
                    ClientWorldBridge.onWorldDisconnect();
                }

                ClientInputFrame inFrame = pendingInput.getAndSet(null);
                if (inFrame == null) {
                    // Still drain any pending world sync batches so chunks are warm before next frame
                    ClientWorldBridge.syncQueue().drainToEngine(engine);
                    LockSupport.parkNanos(5_000_000L); // 5ms idle park
                    continue;
                }

                // 1. Drain chunk/section & block deltas in batched calls (0 ClientLevel access)
                ClientWorldBridge.syncQueue().drainToEngine(engine);

                // 2. Pack DirectByteBuffer FrameIn
                packFrameIn(inFrame, frameInBuf);

                // 3. Single batched tickFrame call (1 JNI call for the entire frame)
                engine.tickFrame(frameInBuf, frameOutBuf);

                // 4. Publish double-buffered snapshot atomically (0 allocations)
                AcousticFrameSnapshot dst = outputSlots[workerOutputWriteIdx];
                dst.readFrom(frameOutBuf, inFrame.tickIndex, engine.getBackendName());
                publishedOutput.set(dst);
                workerOutputWriteIdx ^= 1;
            }
        } catch (Throwable t) {
            SoundPhysicsPerfected.DEBUG_LOGGER.error("Acoustic worker thread terminated unexpectedly", t);
        } finally {
            if (engine != null) {
                try {
                    engine.close();
                } catch (Throwable ignored) {}
            }
            running.set(false);
        }
    }

    private AcousticEngine createConfiguredEngine() {
        Config cfg = Config.getInstance();
        AcousticBackendMode mode = (cfg != null && cfg.acousticBackend != null)
                ? cfg.acousticBackend
                : AcousticBackendMode.AUTO;
        activeConfigMode = mode;
        AcousticEngine engine = AcousticEngineFactory.create(
                mode.toFactoryMode(),
                8,
                materialLutBuf,
                msg -> SoundPhysicsPerfected.DEBUG_LOGGER.info("[USP Acoustic] {}", msg)
        );
        activeBackendLabel = engine.getBackendName();
        return engine;
    }

    private static void packFrameIn(ClientInputFrame src, ByteBuffer dst) {
        dst.putInt(AcousticProtocol.IN_ABI_VERSION, AcousticProtocol.ABI_VERSION);
        dst.putInt(AcousticProtocol.IN_SOURCE_COUNT, src.sourceCount);
        dst.putLong(AcousticProtocol.IN_TICK_INDEX, src.tickIndex);
        dst.putFloat(AcousticProtocol.IN_LISTENER_X, src.listenerX);
        dst.putFloat(AcousticProtocol.IN_LISTENER_Y, src.listenerY);
        dst.putFloat(AcousticProtocol.IN_LISTENER_Z, src.listenerZ);
        dst.putInt(AcousticProtocol.IN_LISTENER_FLAGS, src.listenerFlags);
        dst.putFloat(AcousticProtocol.IN_LOOK_X, src.lookX);
        dst.putFloat(AcousticProtocol.IN_LOOK_Y, src.lookY);
        dst.putFloat(AcousticProtocol.IN_LOOK_Z, src.lookZ);
        dst.putFloat(AcousticProtocol.IN_MAX_RAY_DIST, src.maxRayDist);
        dst.putInt(AcousticProtocol.IN_RAYS_PER_TICK, src.raysPerTick);
        dst.putInt(AcousticProtocol.IN_MAX_BOUNCES, src.maxBounces);
        dst.putFloat(AcousticProtocol.IN_BOUNCE_ENERGY_RETAIN, src.bounceEnergyRetain);
        dst.putFloat(AcousticProtocol.IN_PERMEATION_ABSORPTION, src.permeationAbsorption);
        dst.putFloat(AcousticProtocol.IN_MAX_BLOCKS_PERMEATED, src.maxBlocksPermeated);
        dst.putFloat(AcousticProtocol.IN_EMA_ALPHA, src.emaAlpha);
        dst.putFloat(AcousticProtocol.IN_CACHE_TTL_TICKS, src.cacheTtlTicks);
        dst.putFloat(AcousticProtocol.IN_LOCAL_PROBE_TTL_TICKS, src.localProbeTtlTicks);
        dst.putFloat(AcousticProtocol.IN_GLOBAL_REVERB_INTENSITY, src.globalReverbIntensity);
        dst.putFloat(AcousticProtocol.IN_INDOOR_BIAS, src.indoorBias);
        dst.putFloat(AcousticProtocol.IN_OUTDOOR_BIAS, src.outdoorBias);
        dst.putFloat(AcousticProtocol.IN_AIR_ABSORPTION_RATE, src.airAbsorptionRate);
        dst.putFloat(AcousticProtocol.IN_SOUND_SPEED, src.soundSpeed);
        dst.putFloat(AcousticProtocol.IN_RT60_SABINE_CONSTANT, src.rt60SabineConstant);
        dst.putFloat(AcousticProtocol.IN_MAX_OVERALL_GAIN, src.maxOverallGain);
        dst.putFloat(AcousticProtocol.IN_SEND_FILTER_HF_REDUCTION, src.sendFilterHfReduction);
        dst.putLong(AcousticProtocol.IN_RNG_SEED, 0L);
        dst.putFloat(AcousticProtocol.IN_DIRECTION_SLERP_RATE, src.directionSlerpRate);
        dst.putInt(AcousticProtocol.IN_RESERVED_FLAGS, src.reservedFlags);

        for (int i = 0; i < src.sourceCount; i++) {
            AcousticProtocol.writeSourceIn(
                    dst, i, src.sourceIds[i],
                    src.srcX[i], src.srcY[i], src.srcZ[i],
                    src.srcMaxDist[i], src.srcFlags[i]
            );
        }
    }
}
