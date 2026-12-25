package com.redsmods.sound_physics_perfected.acoustic.mc;

import com.redsmods.sound_physics_perfected.OpenALEffectsHandler;
import com.redsmods.sound_physics_perfected.RaycastingHelper;
import com.redsmods.sound_physics_perfected.SoundPhysicsPerfected;
import com.redsmods.sound_physics_perfected.acoustic.core.*;
import com.redsmods.sound_physics_perfected.config.AcousticBackendMode;
import com.redsmods.sound_physics_perfected.config.Config;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundSource;
import org.lwjgl.openal.AL10;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Pattern;

/**
 * High-performance asynchronous + zero-latency OpenAL acoustic pipeline (ABI v2).
 *
 * Threading invariants:
 * - Client thread ONLY pushes chunk/block deltas via ClientWorldBridge -> WorldSyncQueue and publishes
 *   listener coordinates & underwater state (0 ClientLevel/BlockState access off-thread).
 * - OpenAL SoundEngineExecutor thread calls {@link #onChannelPlay} BEFORE sample #0 plays:
 *   uses preallocated 1-source DirectByteBuffers against the toroidal voxel snapshot (hits 2x2x2
 *   spatial cache in <1 us or runs Rust SIMD 9-ray occlusion + 32x4 bounce reverb in ~20 us).
 * - Dedicated background worker thread maintains listener room metrics & Simple Voice Chat sources.
 */
public final class AcousticPipeline {
    private static final AcousticPipeline INSTANCE = new AcousticPipeline();
    private static final Pattern AMBIENT_PATTERN = Pattern.compile("^[a-z0-9_.-]+:ambient\\..*$");
    private static final Pattern BLOCK_PATTERN = Pattern.compile(".*block\\..*");

    public static final class ClientInputFrame {
        public long tickIndex;
        public float listenerX, listenerY, listenerZ;
        public float lookX, lookY, lookZ;
        public int listenerFlags;
        public float maxRayDist;
        public int raysPerTick;
        public int maxBounces;
        public float blockAbsorption;
        public float occlusionVariation;
        public float maxOcclusion;
        public float emaAlpha;
        public float cacheTtlTicks;
        public float reverbDistance;
        public float globalReverbIntensity;
        public float reverbAttenuationDist;
        public float underwaterFilter;
        public float nonFullOcclusionFactor;
        public float soundSpeed;
        public float rt60SabineConstant;
        public int sourceRays;
        public int sourceBounces;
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

    // Atomic listener state published by client tick (read lock-free by OpenAL thread)
    private volatile boolean listenerReady = false;
    private volatile float listenerX = 0f, listenerY = 64f, listenerZ = 0f;
    private volatile float listenerLookX = 0f, listenerLookY = 0f, listenerLookZ = 1f;
    private volatile boolean listenerUnderwater = false;

    // Metadata passed from SoundEngine.play() on client thread to Channel.play() on audio thread
    private volatile SoundSource lastSoundCategory = SoundSource.MASTER;
    private volatile ResourceLocation lastSoundLocation = null;

    // Live immediate telemetry counters (lock-free)
    private final AtomicLong immediateCount = new AtomicLong(0L);
    private final AtomicLong immediateHits = new AtomicLong(0L);
    private final AtomicLong immediateMisses = new AtomicLong(0L);
    private volatile int lastImmediateNanos = 0;
    private volatile String lastEvalSummary = "none";

    // Double-buffered worker input/output
    private final ClientInputFrame[] inputSlots = { new ClientInputFrame(), new ClientInputFrame() };
    private int clientInputWriteIdx = 0;
    private final AtomicReference<ClientInputFrame> pendingInput = new AtomicReference<>(null);

    private final AcousticFrameSnapshot[] outputSlots = { new AcousticFrameSnapshot(), new AcousticFrameSnapshot() };
    private int workerOutputWriteIdx = 0;
    private final AtomicReference<AcousticFrameSnapshot> publishedOutput = new AtomicReference<>(outputSlots[0]);

    private final ConcurrentHashMap<Long, ExternalSource> externalSources = new ConcurrentHashMap<>();
    private final AtomicLong tickCounter = new AtomicLong(0L);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean reloadRequested = new AtomicBoolean(false);
    private volatile AcousticBackendMode activeConfigMode = null;
    private volatile Thread workerThread = null;
    private volatile String activeBackendLabel = "Starting...";

    // Shared acoustic engine protected by fine-grained lock (held <25us on miss, <1us on cache hit)
    private final Object engineLock = new Object();
    private volatile AcousticEngine sharedEngine = null;

    // Preallocated DirectByteBuffers (0 hot-loop allocations)
    private final ByteBuffer materialLutBuf = AcousticProtocol.allocateDirectLE(AcousticProtocol.MATERIAL_LUT_BYTES);
    private final ByteBuffer workerInBuf = AcousticProtocol.allocateDirectLE(AcousticProtocol.frameInBytes(AcousticProtocol.MAX_SOURCES));
    private final ByteBuffer workerOutBuf = AcousticProtocol.allocateDirectLE(AcousticProtocol.frameOutBytes(AcousticProtocol.MAX_SOURCES));
    private final ByteBuffer immInBuf = AcousticProtocol.allocateDirectLE(AcousticProtocol.frameInBytes(1));
    private final ByteBuffer immOutBuf = AcousticProtocol.allocateDirectLE(AcousticProtocol.frameOutBytes(1));

    private AcousticPipeline() {
        AcousticVoxel.fillDefaultMaterialLut(materialLutBuf);
    }

    public static AcousticPipeline getInstance() {
        return INSTANCE;
    }

    public void setLastSoundMetadata(SoundSource category, ResourceLocation location) {
        this.lastSoundCategory = category != null ? category : SoundSource.MASTER;
        this.lastSoundLocation = location;
    }

    public void updateListenerState(float x, float y, float z, float lookX, float lookY, float lookZ, boolean underwater) {
        this.listenerX = x;
        this.listenerY = y;
        this.listenerZ = z;
        this.listenerLookX = lookX;
        this.listenerLookY = lookY;
        this.listenerLookZ = lookZ;
        this.listenerUnderwater = underwater;
        this.listenerReady = true;
    }

    public void clearListenerState() {
        this.listenerReady = false;
    }

    public void ensureStarted() {
        if (running.compareAndSet(false, true)) {
            Thread t = new Thread(this::workerLoop, "usp-acoustic-worker");
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY);
            this.workerThread = t;
            t.start();
        }
    }

    /**
     * Zero-latency acoustic evaluation invoked from ChannelMixin.play() BEFORE OpenAL plays sample #0.
     */
    public void onChannelPlay(int sourceId, double x, double y, double z, float maxDistance) {
        evaluateSourceImmediate(sourceId, x, y, z, maxDistance, lastSoundCategory, lastSoundLocation, false);
    }

    /**
     * Periodic re-evaluation for moving / sustained sounds (jukeboxes, water, fire, minecarts, mob loops).
     */
    public void onChannelUpdate(int sourceId, double x, double y, double z, float maxDistance,
                                SoundSource category, ResourceLocation location) {
        evaluateSourceImmediate(sourceId, x, y, z, maxDistance, category, location, true);
    }

    private void evaluateSourceImmediate(int sourceId, double x, double y, double z, float maxDistance,
                                         SoundSource category, ResourceLocation location, boolean isMovingUpdate) {
        OpenALEffectsHandler fx = RaycastingHelper.fxHandler;
        if (fx == null || !fx.efxInitialized || sourceId <= 0) {
            return;
        }
        Config cfg = Config.getInstance();
        if (cfg == null || (!cfg.permeation && !cfg.reverb)) {
            fx.setDefaultEnvironment(sourceId);
            return;
        }
        if (!listenerReady) {
            fx.setDefaultEnvironment(sourceId);
            return;
        }

        // Skip relative / UI / non-3D sounds (exact SPR behavior)
        try {
            if (AL10.alGetSourcei(sourceId, AL10.AL_SOURCE_RELATIVE) == AL10.AL_TRUE) {
                fx.setDefaultEnvironment(sourceId);
                return;
            }
        } catch (Throwable ignored) {
            return;
        }

        if (cfg.disableFXOnUI && category == SoundSource.MASTER) {
            fx.setDefaultEnvironment(sourceId);
            return;
        }

        String idStr = location != null ? location.toString() : "";
        if (!idStr.isEmpty()) {
            if (isBlacklisted(idStr, cfg.soundBlacklist)) {
                fx.setDefaultEnvironment(sourceId);
                return;
            }
            if (!cfg.evaluateAmbientSounds && AMBIENT_PATTERN.matcher(idStr).matches()) {
                fx.setDefaultEnvironment(sourceId);
                return;
            }
        }

        float lx = this.listenerX;
        float ly = this.listenerY;
        float lz = this.listenerZ;
        float sx = (float) x;
        float sy = (float) y;
        float sz = (float) z;
        float dx = sx - lx;
        float dy = sy - ly;
        float dz = sz - lz;
        float distSq = dx * dx + dy * dy + dz * dz;
        float maxProc = cfg.procRange > 0 ? (float) cfg.procRange : 256.0f;
        if (distSq > maxProc * maxProc) {
            fx.setDefaultEnvironment(sourceId);
            return;
        }

        // Ensure OpenAL max distance is valid
        float srcMaxDist = maxDistance;
        if (!(Float.isFinite(srcMaxDist) && srcMaxDist > 1.0f)) {
            try {
                srcMaxDist = AL10.alGetSourcef(sourceId, AL10.AL_MAX_DISTANCE);
            } catch (Throwable ignored) {
                srcMaxDist = 16.0f;
            }
        }
        if (!(Float.isFinite(srcMaxDist) && srcMaxDist > 1.0f)) {
            srcMaxDist = 16.0f;
        }

        int sFlags = 0;
        if (category == SoundSource.BLOCKS || (!idStr.isEmpty() && BLOCK_PATTERN.matcher(idStr).matches())) {
            sFlags |= AcousticProtocol.SRC_FLAG_BLOCK_SOUND;
        }
        if (cfg.redirectNonOccludedSounds) {
            sFlags |= AcousticProtocol.SRC_FLAG_REDIRECT_NON_OCCLUDED;
        }

        int listenerFlags = 0;
        if (this.listenerUnderwater) listenerFlags |= AcousticProtocol.LISTENER_FLAG_UNDERWATER;
        if (cfg.permeation) listenerFlags |= AcousticProtocol.LISTENER_FLAG_PERMEATION;
        if (cfg.reverb) listenerFlags |= AcousticProtocol.LISTENER_FLAG_REVERB;

        int reservedFlags = AcousticProtocol.ENGINE_FLAG_SKIP_LISTENER_PASS;
        if (!cfg.soundDirectionEvaluation) {
            reservedFlags |= AcousticProtocol.ENGINE_FLAG_DISABLE_DIRECTION_EVAL;
        }

        float directGain = 1.0f;
        float directCutoff = 1.0f;
        float sg0 = 0f, sg1 = 0f, sg2 = 0f, sg3 = 0f;
        float sc0 = 1f, sc1 = 1f, sc2 = 1f, sc3 = 1f;
        float vx = sx, vy = sy, vz = sz;
        float occ = 0f;
        int outFlags = 0;
        int loadedSec = 0;

        synchronized (engineLock) {
            AcousticEngine engine = sharedEngine;
            if (engine == null) {
                engine = createConfiguredEngine();
                sharedEngine = engine;
            }
            // Drain any pending block/section deltas so new blocks are reflected immediately
            ClientWorldBridge.syncQueue().drainToEngine(engine);

            long tick = tickCounter.get();
            packSingleSourceIn(
                    immInBuf, tick, lx, ly, lz,
                    listenerLookX, listenerLookY, listenerLookZ,
                    listenerFlags, reservedFlags, cfg,
                    sourceId, sx, sy, sz, srcMaxDist, sFlags,
                    isMovingUpdate ? 0.35f : 1.0f
            );

            engine.tickFrame(immInBuf, immOutBuf);
            int status = immOutBuf.getInt(AcousticProtocol.OUT_STATUS_CODE);
            if (status != AcousticProtocol.STATUS_OK) {
                fx.setDefaultEnvironment(sourceId);
                return;
            }

            loadedSec = immOutBuf.getInt(AcousticProtocol.OUT_LOADED_SECTIONS);
            lastImmediateNanos = immOutBuf.getInt(AcousticProtocol.OUT_LAST_TICK_NANOS);
            immediateCount.incrementAndGet();
            if (immOutBuf.getInt(AcousticProtocol.OUT_CACHE_HITS) > 0) {
                immediateHits.incrementAndGet();
            } else {
                immediateMisses.incrementAndGet();
            }

            int base = AcousticProtocol.FRAME_OUT_HEADER_BYTES;
            directGain = immOutBuf.getFloat(base + AcousticProtocol.SRC_OUT_DIRECT_GAIN);
            directCutoff = immOutBuf.getFloat(base + AcousticProtocol.SRC_OUT_DIRECT_GAIN_HF);
            sg0 = immOutBuf.getFloat(base + AcousticProtocol.SRC_OUT_SEND_GAIN_0);
            sg1 = immOutBuf.getFloat(base + AcousticProtocol.SRC_OUT_SEND_GAIN_1);
            sg2 = immOutBuf.getFloat(base + AcousticProtocol.SRC_OUT_SEND_GAIN_2);
            sg3 = immOutBuf.getFloat(base + AcousticProtocol.SRC_OUT_SEND_GAIN_3);
            sc0 = immOutBuf.getFloat(base + AcousticProtocol.SRC_OUT_SEND_CUTOFF_0);
            sc1 = immOutBuf.getFloat(base + AcousticProtocol.SRC_OUT_SEND_CUTOFF_1);
            sc2 = immOutBuf.getFloat(base + AcousticProtocol.SRC_OUT_SEND_CUTOFF_2);
            sc3 = immOutBuf.getFloat(base + AcousticProtocol.SRC_OUT_SEND_CUTOFF_3);
            vx = immOutBuf.getFloat(base + AcousticProtocol.SRC_OUT_VIRTUAL_X);
            vy = immOutBuf.getFloat(base + AcousticProtocol.SRC_OUT_VIRTUAL_Y);
            vz = immOutBuf.getFloat(base + AcousticProtocol.SRC_OUT_VIRTUAL_Z);
            occ = immOutBuf.getFloat(base + AcousticProtocol.SRC_OUT_OCCLUSION);
            outFlags = immOutBuf.getInt(base + AcousticProtocol.SRC_OUT_FLAGS);
        }

        fx.ensureReverbParamsSynced();
        if ((outFlags & AcousticProtocol.SRC_OUT_FLAG_REDIRECTED) != 0) {
            fx.setSoundPosition(sourceId, vx, vy, vz);
        }

        fx.applyFullEnvironment(
                sourceId,
                cfg.permeation ? directGain : 1.0f,
                cfg.permeation ? directCutoff : 1.0f,
                cfg.reverb ? sg0 : 0f,
                cfg.reverb ? sg1 : 0f,
                cfg.reverb ? sg2 : 0f,
                cfg.reverb ? sg3 : 0f,
                sc0, sc1, sc2, sc3,
                cfg.airAbsorption > 0.0f ? cfg.airAbsorption : 1.0f
        );

        lastEvalSummary = String.format(Locale.ROOT,
                "%s sec=%d occ=%.2f dg=%.2f cut=%.2f rev=[%.2f,%.2f,%.2f,%.2f]",
                idStr.isEmpty() ? ("src#" + sourceId) : idStr, loadedSec, occ, directGain, directCutoff, sg0, sg1, sg2, sg3);
        if (cfg.debug != com.redsmods.sound_physics_perfected.config.DebugType.OFF) {
            SoundPhysicsPerfected.DEBUG_LOGGER.info("[USP Sound] {}", lastEvalSummary);
        }
    }

    private static boolean isBlacklisted(String soundName, List<String> blacklist) {
        if (blacklist == null || blacklist.isEmpty()) return false;
        String lower = soundName.toLowerCase(Locale.ROOT);
        for (int i = 0; i < blacklist.size(); i++) {
            String entry = blacklist.get(i);
            if (entry != null && !entry.isEmpty() && lower.contains(entry.toLowerCase(Locale.ROOT).trim())) {
                return true;
            }
        }
        return false;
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
        float evalUs = (lastImmediateNanos > 0 ? lastImmediateNanos : snap.lastTickNanos) / 1000.0f;
        long hits = immediateHits.get();
        long misses = immediateMisses.get();
        long total = hits + misses;
        float hitPct = total > 0 ? (100.0f * hits / total) : 100.0f;
        int sends = RaycastingHelper.fxHandler != null ? RaycastingHelper.fxHandler.getMaxAuxSends() : 0;
        return String.format(Locale.ROOT,
                "[USP] %s | %.1f us | Sec: %d | Aux: %d | Cache: %.0f%% | Enc: %.0f%%",
                snap.backendName,
                evalUs,
                snap.loadedSections,
                sends,
                hitPct,
                snap.listenerEnclosure * 100.0f);
    }

    public String formatDetailedStatus() {
        AcousticFrameSnapshot snap = publishedOutput.get();
        if (snap == null || !snap.valid) {
            return "Unbound Sound Physics | Backend: " + activeBackendLabel + " | No frames processed yet.";
        }
        float evalUs = (lastImmediateNanos > 0 ? lastImmediateNanos : snap.lastTickNanos) / 1000.0f;
        long hits = immediateHits.get();
        long misses = immediateMisses.get();
        long total = hits + misses;
        float hitPct = total > 0 ? (100.0f * hits / total) : 100.0f;
        int sends = RaycastingHelper.fxHandler != null ? RaycastingHelper.fxHandler.getMaxAuxSends() : 0;
        return String.format(Locale.ROOT,
                "Unbound Sound Physics: %s (%d aux buses) | Eval: %.1f us | Sections: %d | Cache: %.1f%% (%d/%d) | Last: %s",
                snap.backendName,
                sends,
                evalUs,
                snap.loadedSections,
                hitPct,
                hits,
                total,
                lastEvalSummary);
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
        synchronized (engineLock) {
            if (sharedEngine != null) {
                try {
                    sharedEngine.close();
                } catch (Throwable ignored) {}
                sharedEngine = null;
            }
        }
    }

    private void workerLoop() {
        try {
            synchronized (engineLock) {
                if (sharedEngine == null) {
                    sharedEngine = createConfiguredEngine();
                }
            }
            while (running.get()) {
                Config cfg = Config.getInstance();
                AcousticBackendMode desired = cfg != null && cfg.acousticBackend != null
                        ? cfg.acousticBackend
                        : AcousticBackendMode.AUTO;
                if (reloadRequested.getAndSet(false) || desired != activeConfigMode) {
                    synchronized (engineLock) {
                        if (sharedEngine != null) {
                            sharedEngine.close();
                        }
                        sharedEngine = createConfiguredEngine();
                    }
                    ClientWorldBridge.onWorldDisconnect();
                }

                ClientInputFrame inFrame = pendingInput.getAndSet(null);
                if (inFrame == null) {
                    synchronized (engineLock) {
                        if (sharedEngine != null) {
                            ClientWorldBridge.syncQueue().drainToEngine(sharedEngine);
                        }
                    }
                    LockSupport.parkNanos(5_000_000L);
                    continue;
                }

                packFrameIn(inFrame, workerInBuf);
                String backendName;
                synchronized (engineLock) {
                    AcousticEngine engine = sharedEngine;
                    if (engine == null) {
                        engine = createConfiguredEngine();
                        sharedEngine = engine;
                    }
                    ClientWorldBridge.syncQueue().drainToEngine(engine);
                    engine.tickFrame(workerInBuf, workerOutBuf);
                    backendName = engine.getBackendName();
                }

                AcousticFrameSnapshot dst = outputSlots[workerOutputWriteIdx];
                dst.readFrom(workerOutBuf, inFrame.tickIndex, backendName);
                publishedOutput.set(dst);
                workerOutputWriteIdx ^= 1;
            }
        } catch (Throwable t) {
            SoundPhysicsPerfected.DEBUG_LOGGER.error("Acoustic worker thread terminated unexpectedly", t);
        } finally {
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

    private static void packSingleSourceIn(ByteBuffer dst, long tick,
                                           float lx, float ly, float lz,
                                           float lookX, float lookY, float lookZ,
                                           int listenerFlags, int reservedFlags, Config cfg,
                                           long sourceId, float sx, float sy, float sz,
                                           float maxDist, int sFlags, float slerpRate) {
        dst.putInt(AcousticProtocol.IN_ABI_VERSION, AcousticProtocol.ABI_VERSION);
        dst.putInt(AcousticProtocol.IN_SOURCE_COUNT, 1);
        dst.putLong(AcousticProtocol.IN_TICK_INDEX, tick);
        dst.putFloat(AcousticProtocol.IN_LISTENER_X, lx);
        dst.putFloat(AcousticProtocol.IN_LISTENER_Y, ly);
        dst.putFloat(AcousticProtocol.IN_LISTENER_Z, lz);
        dst.putInt(AcousticProtocol.IN_LISTENER_FLAGS, listenerFlags);
        dst.putFloat(AcousticProtocol.IN_LOOK_X, lookX);
        dst.putFloat(AcousticProtocol.IN_LOOK_Y, lookY);
        dst.putFloat(AcousticProtocol.IN_LOOK_Z, lookZ);
        dst.putFloat(AcousticProtocol.IN_MAX_RAY_DIST, Math.max(32.0f, cfg.maxRayLength * 16.0f));
        dst.putInt(AcousticProtocol.IN_RAYS_PER_TICK, 16);
        dst.putInt(AcousticProtocol.IN_MAX_BOUNCES, 4);
        dst.putFloat(AcousticProtocol.IN_BLOCK_ABSORPTION, cfg.blockAbsorption > 0.0f ? cfg.blockAbsorption : 1.0f);
        dst.putFloat(AcousticProtocol.IN_OCCLUSION_VARIATION, cfg.occlusionVariation >= 0.0f ? cfg.occlusionVariation : 0.35f);
        dst.putFloat(AcousticProtocol.IN_MAX_OCCLUSION, cfg.maxOcclusion > 0.0f ? cfg.maxOcclusion : 64.0f);
        dst.putFloat(AcousticProtocol.IN_EMA_ALPHA, 0.25f);
        dst.putFloat(AcousticProtocol.IN_CACHE_TTL_TICKS, 5.0f);
        dst.putFloat(AcousticProtocol.IN_REVERB_DISTANCE, cfg.reverbDistance > 0.0f ? cfg.reverbDistance : 1.5f);
        dst.putFloat(AcousticProtocol.IN_GLOBAL_REVERB_INTENSITY, cfg.reverbGain > 0.0f ? cfg.reverbGain : 1.0f);
        dst.putFloat(AcousticProtocol.IN_REVERB_ATTENUATION_DIST, Math.max(0.0f, cfg.reverbAttenuationDistance));
        dst.putFloat(AcousticProtocol.IN_UNDERWATER_FILTER, cfg.underwaterFilter >= 0.0f ? cfg.underwaterFilter : 0.9f);
        dst.putFloat(AcousticProtocol.IN_NON_FULL_OCCLUSION_FACTOR, cfg.nonFullBlockOcclusionFactor >= 0.0f ? cfg.nonFullBlockOcclusionFactor : 0.25f);
        dst.putFloat(AcousticProtocol.IN_SOUND_SPEED, cfg.soundSpeed > 0.0f ? cfg.soundSpeed : 343.0f);
        dst.putFloat(AcousticProtocol.IN_RT60_SABINE_CONSTANT, cfg.rt60SabineConstant > 0.0f ? cfg.rt60SabineConstant : 0.161f);
        dst.putInt(AcousticProtocol.IN_SOURCE_RAYS, cfg.sourceRays >= 8 ? cfg.sourceRays : 32);
        dst.putInt(AcousticProtocol.IN_SOURCE_BOUNCES, cfg.sourceBounces >= 1 ? cfg.sourceBounces : 4);
        dst.putLong(AcousticProtocol.IN_RNG_SEED, 0L);
        dst.putFloat(AcousticProtocol.IN_DIRECTION_SLERP_RATE, slerpRate);
        dst.putInt(AcousticProtocol.IN_RESERVED_FLAGS, reservedFlags);

        AcousticProtocol.writeSourceIn(dst, 0, sourceId, sx, sy, sz, maxDist, sFlags);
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
        dst.putFloat(AcousticProtocol.IN_BLOCK_ABSORPTION, src.blockAbsorption);
        dst.putFloat(AcousticProtocol.IN_OCCLUSION_VARIATION, src.occlusionVariation);
        dst.putFloat(AcousticProtocol.IN_MAX_OCCLUSION, src.maxOcclusion);
        dst.putFloat(AcousticProtocol.IN_EMA_ALPHA, src.emaAlpha);
        dst.putFloat(AcousticProtocol.IN_CACHE_TTL_TICKS, src.cacheTtlTicks);
        dst.putFloat(AcousticProtocol.IN_REVERB_DISTANCE, src.reverbDistance);
        dst.putFloat(AcousticProtocol.IN_GLOBAL_REVERB_INTENSITY, src.globalReverbIntensity);
        dst.putFloat(AcousticProtocol.IN_REVERB_ATTENUATION_DIST, src.reverbAttenuationDist);
        dst.putFloat(AcousticProtocol.IN_UNDERWATER_FILTER, src.underwaterFilter);
        dst.putFloat(AcousticProtocol.IN_NON_FULL_OCCLUSION_FACTOR, src.nonFullOcclusionFactor);
        dst.putFloat(AcousticProtocol.IN_SOUND_SPEED, src.soundSpeed);
        dst.putFloat(AcousticProtocol.IN_RT60_SABINE_CONSTANT, src.rt60SabineConstant);
        dst.putInt(AcousticProtocol.IN_SOURCE_RAYS, src.sourceRays);
        dst.putInt(AcousticProtocol.IN_SOURCE_BOUNCES, src.sourceBounces);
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
