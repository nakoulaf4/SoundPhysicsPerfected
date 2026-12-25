package com.redsmods.sound_physics_perfected.mixin.client;

import com.redsmods.sound_physics_perfected.RaycastingHelper;
import com.redsmods.sound_physics_perfected.acoustic.mc.AcousticPipeline;
import com.redsmods.sound_physics_perfected.config.Config;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.ChannelAccess;
import net.minecraft.client.sounds.SoundEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Map;

import static com.redsmods.sound_physics_perfected.RaycastingHelper.fxHandler;

/**
 * Zero-latency SoundEngine integration:
 * - Initializes 4-bus OpenAL EFX on audio startup and cleans up on shutdown.
 * - Captures sound category & resource location without cancelling or delaying sound playback.
 * - Syncs client world chunks to the toroidal voxel snapshot on tick and smoothly updates
 *   long/moving sounds (jukeboxes, water, fire, minecarts, loops) on the audio executor thread.
 */
@Mixin(value = SoundEngine.class, priority = 9001)
public abstract class SoundSystemMixin {

    @Shadow
    private Map<SoundInstance, ChannelAccess.ChannelHandle> instanceToChannel;

    //? if <1.21.6 {
    @Inject(method = "play(Lnet/minecraft/client/resources/sounds/SoundInstance;)V", at = @At("HEAD"))
    private void onSoundPlay(SoundInstance sound, CallbackInfo ci) {
    //?} else {
    /*@Inject(method = "play(Lnet/minecraft/client/resources/sounds/SoundInstance;)Lnet/minecraft/client/sounds/SoundEngine$PlayResult;", at = @At("HEAD"))
    private void onSoundPlay(SoundInstance sound, CallbackInfoReturnable<SoundEngine.PlayResult> cir) {
    *///?}
        if (!fxHandler.efxInitialized) {
            fxHandler.initializeReverb();
        }
        if (sound != null) {
            AcousticPipeline.getInstance().setLastSoundMetadata(sound.getSource(), sound.getLocation());
        }
    }

    @Inject(
            method = "tick(Z)V",
            at = @At(
                    value = "INVOKE",
                    //? if >=1.21.6
                    /*target = "Lnet/minecraft/client/sounds/SoundEngine;tickInGameSound()V",*/
                    //? if <1.21.6
                    target = "Lnet/minecraft/client/sounds/SoundEngine;tickNonPaused()V",
                    shift = At.Shift.AFTER
            )
    )
    private void onSoundTick(boolean paused, CallbackInfo ci) {
        Minecraft client = Minecraft.getInstance();
        if (client == null || client.level == null || client.player == null) {
            AcousticPipeline.getInstance().clearListenerState();
            return;
        }
        if (!fxHandler.efxInitialized) {
            fxHandler.initializeReverb();
        }
        if (paused) {
            return;
        }

        // 1. Sync chunks incrementally into toroidal voxel snapshot & update listener metrics
        RaycastingHelper.castBouncingRaysAndDetectSFX(client.level, client.player);

        // 2. Smoothly re-evaluate active long/moving sounds (staggered across soundUpdateInterval ticks)
        Config cfg = Config.getInstance();
        if (cfg != null && cfg.updateMovingSounds && fxHandler.efxInitialized && instanceToChannel != null && !instanceToChannel.isEmpty()) {
            int interval = Math.max(1, cfg.soundUpdateInterval);
            long gameTime = client.level.getGameTime();
            AcousticPipeline pipeline = AcousticPipeline.getInstance();

            for (Map.Entry<SoundInstance, ChannelAccess.ChannelHandle> entry : instanceToChannel.entrySet()) {
                SoundInstance sound = entry.getKey();
                ChannelAccess.ChannelHandle handle = entry.getValue();
                if (sound == null || handle == null || handle.isStopped()) {
                    continue;
                }
                if (sound.getAttenuation() == SoundInstance.Attenuation.NONE || sound.isRelative()) {
                    continue;
                }
                if (((gameTime + sound.hashCode()) % interval) != 0L) {
                    continue;
                }
                final double sx = sound.getX();
                final double sy = sound.getY();
                final double sz = sound.getZ();
                final float maxDist = Math.max(16.0f, 16.0f * Math.max(1.0f, sound.getVolume()));
                final var cat = sound.getSource();
                final var loc = sound.getLocation();
                handle.execute(channel -> {
                    int sourceId = ((SourceAccessor) channel).getSource();
                    pipeline.onChannelUpdate(sourceId, sx, sy, sz, maxDist, cat, loc);
                });
            }
        }
    }

    @Inject(method = "destroy()V", at = @At("HEAD"))
    private void onAudioEngineStop(CallbackInfo ci) {
        fxHandler.cleanupEFXResources();
    }

    @Inject(method = "loadLibrary()V", at = @At("TAIL"))
    private void onAudioEngineStart(CallbackInfo ci) {
        fxHandler.efxInitialized = false;
        fxHandler.initializeReverb();
        AcousticPipeline.getInstance().ensureStarted();
    }
}
