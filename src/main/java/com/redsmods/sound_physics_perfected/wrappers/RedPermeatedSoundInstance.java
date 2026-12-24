package com.redsmods.sound_physics_perfected.wrappers;

import com.redsmods.sound_physics_perfected.RaycastingHelper;
import com.redsmods.sound_physics_perfected.config.Config;
import lombok.Getter;
import net.minecraft.client.resources.sounds.Sound;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.openal.AL10;

import static com.redsmods.sound_physics_perfected.RaycastingHelper.fxHandler;
import static org.joml.Math.lerp;

public class RedPermeatedSoundInstance extends RedTickableInstance {
    @Getter float permeationIndex;
    int tickCount = 0;
    private int id;
    private boolean sourceSet = false;
    private float targetMuffle;
    private float directGainHf;
    private float targetDirectGainHf;
    private float reverbSendGain;
    private float targetReverbSendGain;
    private float reverbSendGainHf;
    private float targetReverbSendGainHf;

    public RedPermeatedSoundInstance(ResourceLocation soundID, Sound sound, SoundSource category, Vec3 position, float volume, float pitch, SoundInstance wrapped, float permeationIndex, float attenuationMultiplier) {
        super(soundID, sound, category,position, volume, pitch, wrapped, attenuationMultiplier);
        this.permeationIndex = clamp(permeationIndex, 0.01f, 1.0f);
        this.targetMuffle = this.permeationIndex;
        this.directGainHf = this.permeationIndex;
        this.targetDirectGainHf = this.permeationIndex;
        this.reverbSendGain = 0.0f;
        this.targetReverbSendGain = 0.0f;
        this.reverbSendGainHf = 0.7f;
        this.targetReverbSendGainHf = 0.7f;
        super.updatePos();
        super.updateVolume();
        updateMuffle();
    }

    public void setPermeationIndex(float permeationIndex) {
        if (super.isStopped()) return;
        this.targetMuffle = clamp(permeationIndex, 0.01f, 1.0f);
    }

    public void setAcousticFilterTargets(float directGain, float directGainHf, float reverbSendGain, float reverbSendGainHf) {
        if (super.isStopped()) return;
        this.targetMuffle = clamp(directGain, 0.01f, 1.0f);
        this.targetDirectGainHf = clamp(directGainHf, 0.01f, 1.0f);
        this.targetReverbSendGain = clamp(reverbSendGain, 0.0f, 1.0f);
        this.targetReverbSendGainHf = clamp(reverbSendGainHf, 0.05f, 1.0f);
    }

    public int getOpenAlSourceId() {
        return sourceSet ? id : -1;
    }

    @Override
    public void tick() {
        super.updateWrapped();
        tickCount++;
        if (super.isStopped()) return;
        if (Config.getInstance().tickRate > 0 && tickCount % Config.getInstance().tickRate == 0) {
            RaycastingHelper.registerActivePermeatedSound(this);
        }
        super.updatePos();
        super.updateVolume();
        super.updatePitch();
        updateMuffle();
    }

    public void updateMuffle() {
        float smooth = 0.35f;
        permeationIndex += (targetMuffle - permeationIndex) * smooth;
        directGainHf += (targetDirectGainHf - directGainHf) * smooth;
        reverbSendGain += (targetReverbSendGain - reverbSendGain) * smooth;
        reverbSendGainHf += (targetReverbSendGainHf - reverbSendGainHf) * smooth;

        if (Math.abs(targetMuffle - permeationIndex) <= 0.002f) permeationIndex = targetMuffle;
        if (Math.abs(targetDirectGainHf - directGainHf) <= 0.002f) directGainHf = targetDirectGainHf;
        if (Math.abs(targetReverbSendGain - reverbSendGain) <= 0.002f) reverbSendGain = targetReverbSendGain;
        if (Math.abs(targetReverbSendGainHf - reverbSendGainHf) <= 0.002f) reverbSendGainHf = targetReverbSendGainHf;

        if (sourceSet && AL10.alIsSource(id)) {
            Config cfg = Config.getInstance();
            boolean applyDirect = cfg != null && cfg.permeation;
            boolean applyReverb = cfg != null && cfg.reverb && cfg.legacyReverb == com.redsmods.sound_physics_perfected.ReverbHelpers.LegacyReverb.MODERN;
            fxHandler.applySourceDirectAndSend(id, permeationIndex, directGainHf, reverbSendGain, reverbSendGainHf, applyDirect, applyReverb);
        }
    }

    public void setSource(int id) {
        sourceSet = true;
        this.id = id;
    }

    private static float clamp(float a, float b, float c) {
        return Math.min(Math.max(a,b),c);
    }
}
