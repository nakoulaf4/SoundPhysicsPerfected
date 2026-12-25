package com.redsmods.sound_physics_perfected.mixin.client;

import com.mojang.blaze3d.audio.Channel;
import com.redsmods.sound_physics_perfected.OpenALEffectsHandler;
import com.redsmods.sound_physics_perfected.acoustic.mc.AcousticPipeline;
import com.redsmods.sound_physics_perfected.config.Config;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Direct zero-latency OpenAL Channel hooks:
 * 1. Fixes the OpenAL Soft 1.22.0-1.23.1 AL_REFERENCE_DISTANCE == 0 reverb mute bug (MC 1.21.1).
 * 2. Evaluates full 9-ray occlusion + 4-band multi-bounce reverb + shared-airspace redirection
 *    synchronously on the OpenAL executor thread BEFORE sample #0 plays (0 ms onset delay).
 */
@Mixin(Channel.class)
public class ChannelMixin {

    @Shadow
    @Final
    private int source;

    @Unique
    private Vec3 usp$pos;

    @Unique
    private float usp$maxDistance = 16.0f;

    @Inject(method = "setSelfPosition", at = @At("HEAD"))
    private void usp$capturePosition(Vec3 pos, CallbackInfo ci) {
        this.usp$pos = pos;
    }

    @ModifyVariable(method = "linearAttenuation", at = @At("HEAD"), ordinal = 0, argsOnly = true)
    private float usp$scaleAttenuation(float distance) {
        Config cfg = Config.getInstance();
        if (cfg == null) {
            return distance;
        }
        float factor = Math.max(0.1f, Math.min(2.0f, cfg.attenuationFactor));
        return distance / factor;
    }

    @Inject(method = "linearAttenuation", at = @At("RETURN"))
    private void usp$applyOpenAlSoftWorkaround(float distance, CallbackInfo ci) {
        this.usp$maxDistance = distance;
        OpenALEffectsHandler.applyReferenceDistanceWorkaround(this.source, distance);
    }

    @Inject(method = "play", at = @At("HEAD"))
    private void usp$evaluateBeforePlay(CallbackInfo ci) {
        Vec3 pos = this.usp$pos;
        if (pos == null) {
            return;
        }
        AcousticPipeline.getInstance().onChannelPlay(this.source, pos.x, pos.y, pos.z, this.usp$maxDistance);
    }
}
