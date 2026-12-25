package com.redsmods.sound_physics_perfected;

import com.redsmods.sound_physics_perfected.ReverbHelpers.EnhancedReverbData;
import com.redsmods.sound_physics_perfected.acoustic.core.AcousticFrameSnapshot;
import com.redsmods.sound_physics_perfected.acoustic.core.AcousticProtocol;
import com.redsmods.sound_physics_perfected.acoustic.mc.AcousticPipeline;
import com.redsmods.sound_physics_perfected.acoustic.mc.ClientWorldBridge;
import com.redsmods.sound_physics_perfected.config.Config;
import com.redsmods.sound_physics_perfected.storageclasses.SoundData;
import com.redsmods.sound_physics_perfected.wrappers.RedPermeatedSoundInstance;
import com.redsmods.sound_physics_perfected.wrappers.RedTickableInstance;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Unique;

import java.util.ArrayList;
import java.util.LinkedList;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Client-side acoustic coordinator:
 * 1. Incrementally syncs client chunks into the lock-free toroidal voxel snapshot.
 * 2. Publishes exact camera/eye position & underwater state for zero-latency OpenAL Channel.play() evaluation.
 * 3. Submits lightweight background room-metrics frames for F3 HUD & Simple Voice Chat integration.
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

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(RaycastingHelper::shutdown, "usp-acoustic-shutdown"));
    }

    public static void registerActivePermeatedSound(RedPermeatedSoundInstance sound) {
        // No-op: sounds are now evaluated directly on OpenAL Channel.play() with zero delay.
    }

    public static boolean isTrackedOpenAlSource(int sourceId) {
        return false;
    }

    public static void castBouncingRaysAndDetectSFX(Level world, Player player) {
        try {
            if (world == null || player == null) return;
            Minecraft client = Minecraft.getInstance();
            if (client == null) return;

            Config cfg = Config.getInstance();
            // Use main camera position when available (matches SPR's exact ear position!)
            Vec3 earPos = (client.gameRenderer != null && client.gameRenderer.getMainCamera() != null)
                    ? client.gameRenderer.getMainCamera().getPosition()
                    : player.getEyePosition();
            playerEyePos = earPos;

            float lx = (float) earPos.x;
            float ly = (float) earPos.y;
            float lz = (float) earPos.z;
            Vec3 look = player.getLookAngle();
            boolean underwater = player.isUnderWater();

            // 1. Sync chunk snapshot incrementally on client thread (boundary-only on chunk movement)
            if (world instanceof ClientLevel clientLevel) {
                int lcx = ((int) Math.floor(lx)) >> 4;
                int lcz = ((int) Math.floor(lz)) >> 4;
                int radius = Math.min(Math.max(cfg != null ? cfg.maxRayLength : 4, 3), 7);
                ClientWorldBridge.ensureLevelSynced(clientLevel, lcx, lcz, radius);
            }

            AcousticPipeline pipeline = AcousticPipeline.getInstance();
            pipeline.ensureStarted();

            // 2. Publish atomic listener state for instant zero-latency ChannelMixin.play()
            pipeline.updateListenerState(lx, ly, lz, (float) look.x, (float) look.y, (float) look.z, underwater);

            // 3. Submit lightweight background room-metrics pass (and any Simple Voice Chat sources)
            AcousticPipeline.ClientInputFrame in = pipeline.acquireClientInputBuffer();
            in.tickIndex = pipeline.nextTickIndex();
            in.listenerX = lx;
            in.listenerY = ly;
            in.listenerZ = lz;
            in.lookX = (float) look.x;
            in.lookY = (float) look.y;
            in.lookZ = (float) look.z;

            int flags = 0;
            if (underwater) flags |= AcousticProtocol.LISTENER_FLAG_UNDERWATER;
            if (cfg == null || cfg.permeation) flags |= AcousticProtocol.LISTENER_FLAG_PERMEATION;
            if (cfg == null || cfg.reverb) flags |= AcousticProtocol.LISTENER_FLAG_REVERB;
            in.listenerFlags = flags;

            in.maxRayDist = Math.max(32.0f, (cfg != null ? cfg.maxRayLength : 4) * 16.0f);
            in.raysPerTick = Math.max(8, Math.min(64, ((cfg != null ? cfg.raysCast : 128) + 3) / 4));
            in.maxBounces = Math.max(1, Math.min(8, cfg != null ? cfg.raysBounced : 4));
            in.blockAbsorption = cfg != null ? cfg.blockAbsorption : 1.0f;
            in.occlusionVariation = cfg != null ? cfg.occlusionVariation : 0.35f;
            in.maxOcclusion = cfg != null ? cfg.maxOcclusion : 64.0f;
            in.emaAlpha = 0.25f;
            in.cacheTtlTicks = 5.0f;
            in.reverbDistance = cfg != null ? cfg.reverbDistance : 1.5f;
            in.globalReverbIntensity = cfg != null ? cfg.reverbGain : 1.0f;
            in.reverbAttenuationDist = cfg != null ? cfg.reverbAttenuationDistance : 0.0f;
            in.underwaterFilter = cfg != null ? cfg.underwaterFilter : 0.9f;
            in.nonFullOcclusionFactor = cfg != null ? cfg.nonFullBlockOcclusionFactor : 0.25f;
            in.soundSpeed = cfg != null ? cfg.soundSpeed : 343.0f;
            in.rt60SabineConstant = cfg != null ? cfg.rt60SabineConstant : 0.161f;
            in.sourceRays = cfg != null ? cfg.sourceRays : 32;
            in.sourceBounces = cfg != null ? cfg.sourceBounces : 4;
            in.directionSlerpRate = 0.35f;
            in.reservedFlags = 0;

            pipeline.submitClientInputFrame(in);
        } catch (Exception e) {
            SoundPhysicsPerfected.DEBUG_LOGGER.error("Error in acoustic pipeline tick", e);
        }
    }

    public static void playQueuedObjects() {
        // Legacy no-op
    }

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

    public static void shutdown() {
        AcousticPipeline.getInstance().shutdown();
    }
}
