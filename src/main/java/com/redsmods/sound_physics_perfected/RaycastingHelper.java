package com.redsmods.sound_physics_perfected;

import com.redsmods.sound_physics_perfected.ReverbHelpers.EnhancedReverbData;
import com.redsmods.sound_physics_perfected.acoustic.core.AcousticFrameSnapshot;
import com.redsmods.sound_physics_perfected.acoustic.core.AcousticProtocol;
import com.redsmods.sound_physics_perfected.acoustic.mc.AcousticPipeline;
import com.redsmods.sound_physics_perfected.acoustic.mc.ClientWorldBridge;
import com.redsmods.sound_physics_perfected.config.Config;
import com.redsmods.sound_physics_perfected.config.DebugType;
import com.redsmods.sound_physics_perfected.config.RedsAttenuationType;
import com.redsmods.sound_physics_perfected.storageclasses.SoundData;
import com.redsmods.sound_physics_perfected.wrappers.RedPermeatedSoundInstance;
import com.redsmods.sound_physics_perfected.wrappers.RedTickableInstance;
//? if neoforge && =1.21.1 {
import dev.ryanhcode.sable.companion.SableCompanion;
import dev.ryanhcode.sable.companion.SubLevelAccess;
//?}
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Unique;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Refactored lock-free client-side acoustic coordinator.
 * All raytracing and permeation work runs asynchronously on ONE dedicated background worker
 * (Rust + JNI or Pure-Java zero-allocation fallback) over an isolated read-only voxel snapshot.
 * Background threads NEVER access ClientLevel or BlockState.
 */
public class RaycastingHelper {

    public static final Queue<RedTickableInstance> tickQueue = new LinkedList<>();
    public static final Queue<RedPermeatedSoundInstance> permeatedTickQueue = new LinkedList<>();
    public static final Queue<SoundData> soundQueue = new LinkedList<>();
    public static final ArrayList<SoundInstance> notProcd = new ArrayList<>();
    public static final Queue<RedPermeatedSoundInstance> FXQueue = new LinkedList<>();

    public static final ConcurrentHashMap<SoundInstance, RedTickableInstance> soundInstanceMap = new ConcurrentHashMap<>();
    public static final ConcurrentHashMap<SoundInstance, RedPermeatedSoundInstance> soundPermInstanceMap = new ConcurrentHashMap<>();

    @Unique
    public static OpenALEffectsHandler fxHandler = new OpenALEffectsHandler();
    public static Vec3 playerEyePos = new Vec3(0, 0, 0);

    // Preallocated client-thread tracking lists (avoid per-tick collection/future churn)
    private static final ArrayList<RedTickableInstance> activeTrackedSounds = new ArrayList<>(128);
    private static final ArrayList<SoundInstance> pendingPlayQueue = new ArrayList<>(64);
    private static final BitSet trackedOpenAlIds = new BitSet(512);

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(RaycastingHelper::shutdown, "spp-acoustic-shutdown"));
    }

    public static void registerActivePermeatedSound(RedPermeatedSoundInstance sound) {
        if (sound != null && !activeTrackedSounds.contains(sound)) {
            activeTrackedSounds.add(sound);
        }
    }

    public static boolean isTrackedOpenAlSource(int sourceId) {
        return sourceId >= 0 && sourceId < 512 && trackedOpenAlIds.get(sourceId);
    }

    /**
     * Client-tick entry point invoked from SoundSystemMixin.onSoundTick.
     * 1. Incrementally syncs client chunks into the lock-free WorldSyncQueue.
     * 2. Applies latest double-buffered AcousticFrameSnapshot to active sounds & spawns queued sounds.
     * 3. Publishes the next zero-allocation ClientInputFrame to the dedicated audio-raytrace worker.
     */
    public static void castBouncingRaysAndDetectSFX(Level world, Player player) {
        try {
            if (world == null || player == null) return;
            Minecraft client = Minecraft.getInstance();
            if (client == null || client.getSoundManager() == null) return;

            Config cfg = Config.getInstance();
            playerEyePos = player.getEyePosition();
            float lx = (float) playerEyePos.x;
            float ly = (float) playerEyePos.y;
            float lz = (float) playerEyePos.z;

            // 1. Sync chunk snapshot on client thread (boundary-only on chunk movement)
            if (world instanceof ClientLevel clientLevel) {
                int lcx = ((int) Math.floor(lx)) >> 4;
                int lcz = ((int) Math.floor(lz)) >> 4;
                ClientWorldBridge.ensureLevelSynced(clientLevel, lcx, lcz, Math.min(Math.max(cfg.maxRayLength, 3), 7));
            }

            AcousticPipeline pipeline = AcousticPipeline.getInstance();
            pipeline.ensureStarted();
            AcousticFrameSnapshot snap = pipeline.getLatestSnapshot();

            // 2. Drain any tickable registrations from legacy queues
            while (!tickQueue.isEmpty()) {
                RedTickableInstance inst = tickQueue.poll();
                if (inst != null && !inst.isStopped() && !activeTrackedSounds.contains(inst)) {
                    activeTrackedSounds.add(inst);
                }
            }
            while (!permeatedTickQueue.isEmpty()) {
                RedPermeatedSoundInstance inst = permeatedTickQueue.poll();
                if (inst != null && !inst.isStopped() && !activeTrackedSounds.contains(inst)) {
                    activeTrackedSounds.add(inst);
                }
            }

            // 3. Apply latest published snapshot to active tracked sounds (zero allocations)
            trackedOpenAlIds.clear();
            for (int i = activeTrackedSounds.size() - 1; i >= 0; i--) {
                RedTickableInstance inst = activeTrackedSounds.get(i);
                if (inst == null || inst.isStopped()) {
                    activeTrackedSounds.remove(i);
                    continue;
                }
                if (inst instanceof RedPermeatedSoundInstance perm) {
                    int alId = perm.getOpenAlSourceId();
                    if (alId >= 0 && alId < 512) {
                        trackedOpenAlIds.set(alId);
                    }
                }
                if (snap != null && snap.valid) {
                    int idx = snap.findSourceIndex(inst.getAcousticSourceId());
                    if (idx >= 0) {
                        applySnapshotToInstance(inst, snap, idx, lx, ly, lz, cfg);
                    }
                }
            }

            // 4. Spawn newly queued sounds without blocking and register for tracking
            while (!soundQueue.isEmpty()) {
                SoundData data = soundQueue.poll();
                if (data == null || data.sound == null) continue;
                spawnTrackedSound(client, world, data, snap, lx, ly, lz, cfg);
            }

            // 5. Build and submit zero-allocation ClientInputFrame for the dedicated worker thread
            AcousticPipeline.ClientInputFrame in = pipeline.acquireClientInputBuffer();
            in.tickIndex = pipeline.nextTickIndex();
            in.listenerX = lx;
            in.listenerY = ly;
            in.listenerZ = lz;

            Vec3 look = player.getLookAngle();
            in.lookX = (float) look.x;
            in.lookY = (float) look.y;
            in.lookZ = (float) look.z;

            int flags = 0;
            if (player.isUnderWater()) flags |= AcousticProtocol.LISTENER_FLAG_UNDERWATER;
            if (cfg.permeation) flags |= AcousticProtocol.LISTENER_FLAG_PERMEATION;
            if (cfg.reverb) flags |= AcousticProtocol.LISTENER_FLAG_REVERB;
            in.listenerFlags = flags;

            in.maxRayDist = Math.max(16.0f, cfg.maxRayLength * 16.0f);
            // Temporal amortization: emit N / 4 QMC rays per tick for smooth, ultra-fast room convergence
            in.raysPerTick = Math.max(8, Math.min(512, (cfg.raysCast + 3) / 4));
            in.maxBounces = Math.max(0, Math.min(16, cfg.raysBounced));
            in.bounceEnergyRetain = (float) Math.max(0.1, Math.min(0.99, cfg.bounceAbsorptionMultiplier));
            in.permeationAbsorption = (float) Math.max(0.01, Math.min(0.99, cfg.permeationAbsorption));
            in.maxBlocksPermeated = (float) Math.max(0.5, Math.min(32.0, cfg.maxBlocksPermeated));
            in.emaAlpha = 0.25f;
            in.cacheTtlTicks = 5.0f;        // ~250ms spatial cache TTL
            in.localProbeTtlTicks = 10.0f;  // ~500ms local source context probe TTL
            in.globalReverbIntensity = cfg.globalReverbIntensity;
            in.indoorBias = cfg.indoorBias;
            in.outdoorBias = cfg.outdoorBias;
            in.airAbsorptionRate = cfg.airAbsorptionRate;
            in.soundSpeed = cfg.soundSpeed;
            in.rt60SabineConstant = cfg.rt60SabineConstant;
            in.maxOverallGain = cfg.maxOverallGain;
            in.sendFilterHfReduction = cfg.sendFilterHfReduction;
            in.directionSlerpRate = 0.35f;
            in.reservedFlags = 0;

            int trackedCount = activeTrackedSounds.size();
            for (int i = 0; i < trackedCount; i++) {
                RedTickableInstance inst = activeTrackedSounds.get(i);
                if (inst.isStopped()) continue;
                float sx = (float) inst.getOriginalX();
                float sy = (float) inst.getOriginalY();
                float sz = (float) inst.getOriginalZ();
                //? if neoforge && =1.21.1 {
                SubLevelAccess sub = SableCompanion.INSTANCE.getContaining(world, inst.getOriginalPosition());
                if (sub != null) {
                    Vec3 transformed = sub.logicalPose().transformPosition(inst.getOriginalPosition());
                    sx = (float) transformed.x;
                    sy = (float) transformed.y;
                    sz = (float) transformed.z;
                }
                //?}
                float maxDist = Math.max(16.0f, Math.min(cfg.maxRayLength * 16.0f, 16.0f * Math.max(1.0f, inst.getOriginalVolume())));
                in.addSource(inst.getAcousticSourceId(), sx, sy, sz, maxDist, 0);
            }

            pipeline.submitClientInputFrame(in);
        } catch (Exception e) {
            SoundPhysicsPerfected.DEBUG_LOGGER.error("Error in acoustic pipeline tick", e);
        }
    }

    private static void applySnapshotToInstance(RedTickableInstance inst, AcousticFrameSnapshot snap, int idx,
                                                float lx, float ly, float lz, Config cfg) {
        float directGain = snap.directGain[idx];
        float directGainHf = snap.directGainHf[idx];
        float revSendGain = snap.reverbSendGain[idx];
        float revSendHf = snap.reverbSendGainHf[idx];
        float vx = snap.virtualX[idx];
        float vy = snap.virtualY[idx];
        float vz = snap.virtualZ[idx];

        float dx = vx - lx;
        float dy = vy - ly;
        float dz = vz - lz;
        float dist = Math.max(0.01f, (float) Math.sqrt(dx * dx + dy * dy + dz * dz));

        float attenuationMult = 1.0f;
        if (cfg.attenuationType == RedsAttenuationType.VERCIDIUM_INVERSE_SQUARE) {
            attenuationMult = 1.0f / (dist * dist);
        } else if (cfg.attenuationType == RedsAttenuationType.VERCIDIUM_LINEAR) {
            attenuationMult = 1.0f / dist;
        }

        float baseVol = inst.getOriginalVolume();
        float targetVol = Math.max(0.0f, Math.min(1.0f, baseVol * attenuationMult * (cfg.permeation ? directGain : 1.0f)));
        inst.setTargetPosition(vx, vy, vz);
        inst.setTargetVolume(targetVol);
        inst.setAttenuationMultiplier(attenuationMult);

        if (inst instanceof RedPermeatedSoundInstance perm) {
            perm.setAcousticFilterTargets(directGain, directGainHf, revSendGain, revSendHf);
        }
    }

    private static void spawnTrackedSound(Minecraft client, Level world, SoundData data, AcousticFrameSnapshot snap,
                                          float lx, float ly, float lz, Config cfg) {
        SoundInstance raw = data.sound;
        SoundInstance original = (raw instanceof RedSoundInstance rsi) ? rsi.getOriginal() : raw;
        if (original == null) return;

        Vec3 pos = data.position;
        //? if neoforge && =1.21.1 {
        SubLevelAccess sub = SableCompanion.INSTANCE.getContaining(world, pos);
        if (sub != null) {
            pos = sub.logicalPose().transformPosition(pos);
        }
        //?}
        float dx = (float) pos.x - lx;
        float dy = (float) pos.y - ly;
        float dz = (float) pos.z - lz;
        float dist = Math.max(0.01f, (float) Math.sqrt(dx * dx + dy * dy + dz * dz));

        float attenuationMult = 1.0f;
        if (cfg.attenuationType == RedsAttenuationType.VERCIDIUM_INVERSE_SQUARE) {
            attenuationMult = 1.0f / (dist * dist);
        } else if (cfg.attenuationType == RedsAttenuationType.VERCIDIUM_LINEAR) {
            attenuationMult = 1.0f / dist;
        }

        float baseVol = original.getVolume();
        float initVol = Math.max(0.01f, Math.min(1.0f, baseVol * attenuationMult));
        float initPitch = Math.max(0.5f, Math.min(2.0f, original.getPitch()));
        ResourceLocation soundId = original.getLocation();

        if (cfg.permeation) {
            RedPermeatedSoundInstance perm = new RedPermeatedSoundInstance(
                    soundId, original.getSound(), original.getSource(),
                    pos, initVol, initPitch, original, 1.0f, attenuationMult
            );
            if (snap != null && snap.valid) {
                perm.setAcousticFilterTargets(1.0f, 1.0f, snap.gain, snap.gainHf * cfg.sendFilterHfReduction);
            }
            soundPermInstanceMap.put(original, perm);
            activeTrackedSounds.add(perm);
            pendingPlayQueue.add(perm);
        } else {
            RedTickableInstance tickable = new RedTickableInstance(
                    soundId, original.getSound(), original.getSource(),
                    pos, initVol, initPitch, original, attenuationMult
            );
            soundInstanceMap.put(original, tickable);
            activeTrackedSounds.add(tickable);
            pendingPlayQueue.add(tickable);
        }

        if (cfg.debug == DebugType.ACTION_BAR && client.player != null) {
            client.player.displayClientMessage(Component.literal(original.toString()), true);
        } else if (cfg.debug == DebugType.CHAT && client.player != null) {
            client.player.displayClientMessage(Component.literal(original.toString()), false);
        }
    }

    public static void playQueuedObjects() {
        if (pendingPlayQueue.isEmpty()) {
            notProcd.clear();
            return;
        }
        Minecraft client = Minecraft.getInstance();
        if (client != null && client.getSoundManager() != null) {
            for (int i = 0; i < pendingPlayQueue.size(); i++) {
                SoundInstance s = pendingPlayQueue.get(i);
                if (s != null) {
                    client.getSoundManager().play(s);
                }
            }
        }
        pendingPlayQueue.clear();
        notProcd.clear();
    }

    // Legacy compatibility getters backed by lock-free AcousticFrameSnapshot (used only by LegacyReverb modes / diagnostics)
    public static EnhancedReverbData getEnhancedReverbData() {
        AcousticFrameSnapshot snap = AcousticPipeline.getInstance().getLatestSnapshot();
        if (snap == null || !snap.valid) {
            return new EnhancedReverbData(0.3, 0.01, 0.0, 4.0, 0.2, "generic_room", false);
        }
        boolean indoors = snap.skyRatio < 0.35f;
        String profile = indoors ? (snap.meanFreePath > 16.0f ? "cathedral" : "generic_room") : "outdoor";
        return new EnhancedReverbData(
                snap.decayTime,
                snap.reflectionsDelay,
                snap.lateReverbGain,
                snap.meanFreePath * 0.75,
                snap.avgAbsorption,
                profile,
                indoors
        );
    }

    public static double getDistanceFromWallEcho() {
        AcousticFrameSnapshot snap = AcousticPipeline.getInstance().getLatestSnapshot();
        return (snap != null && snap.valid) ? snap.meanFreePath : 16.0;
    }

    public static double getDistanceFromWallEchoDenom() {
        AcousticFrameSnapshot snap = AcousticPipeline.getInstance().getLatestSnapshot();
        return (snap != null && snap.valid) ? 1.0 : 0.0;
    }

    public static int getReverbStrength() {
        AcousticFrameSnapshot snap = AcousticPipeline.getInstance().getLatestSnapshot();
        return (snap != null && snap.valid) ? Math.round(snap.listenerEnclosure * 100.0f) : 0;
    }

    public static int getReverbDenom() {
        AcousticFrameSnapshot snap = AcousticPipeline.getInstance().getLatestSnapshot();
        return (snap != null && snap.valid) ? 100 : 0;
    }

    public static int getOutdoorLeak() {
        AcousticFrameSnapshot snap = AcousticPipeline.getInstance().getLatestSnapshot();
        return (snap != null && snap.valid) ? Math.round(snap.skyRatio * 100.0f) : 100;
    }

    public static int getOutdoorLeakDenom() {
        AcousticFrameSnapshot snap = AcousticPipeline.getInstance().getLatestSnapshot();
        return (snap != null && snap.valid) ? 100 : 0;
    }

    public static double getWeightedReverbStrength() {
        AcousticFrameSnapshot snap = AcousticPipeline.getInstance().getLatestSnapshot();
        return (snap != null && snap.valid) ? snap.listenerEnclosure * 100.0 : 0.0;
    }

    public static double getEarlyReflectionRatio() {
        AcousticFrameSnapshot snap = AcousticPipeline.getInstance().getLatestSnapshot();
        return (snap != null && snap.valid) ? Math.min(1.0, snap.reflectionsGain) : 0.0;
    }

    public static void shutdown() {
        AcousticPipeline.getInstance().shutdown();
    }
}
