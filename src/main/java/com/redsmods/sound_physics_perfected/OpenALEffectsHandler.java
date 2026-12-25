package com.redsmods.sound_physics_perfected;

import com.redsmods.sound_physics_perfected.acoustic.core.AcousticFrameSnapshot;
import com.redsmods.sound_physics_perfected.config.Config;
import org.lwjgl.openal.AL10;
import org.lwjgl.openal.AL11;
import org.lwjgl.openal.ALC10;
import org.lwjgl.openal.EXTEfx;

import java.util.regex.Pattern;

import static org.lwjgl.openal.EXTEfx.*;

/**
 * 4-Bus OpenAL Soft EFX EAXReverb + Per-Source Lowpass Occlusion & Air Absorption Handler.
 *
 * Drives 4 calibrated multi-decay reverb buses simultaneously:
 *   Bus 0: 0.15s tight early reflections (corridors, small rooms)
 *   Bus 1: 0.55s medium wooden rooms / tunnels
 *   Bus 2: 1.68s stone halls / medium caves
 *   Bus 3: 4.142s deep caverns / ravines / cathedrals
 *
 * Includes the critical OpenAL Soft 1.22.0-1.23.1 AL_REFERENCE_DISTANCE workaround so
 * Minecraft 1.21.1 actually renders EFX reverb on every positioned sound source.
 */
public class OpenALEffectsHandler {
    private static final Pattern REFERENCE_DISTANCE_BUG_VERSION = Pattern.compile("1\\.22\\.\\d+|1\\.23\\.[01]");
    private static volatile Boolean referenceDistanceBug = null;

    private final int[] auxFXSlots = new int[4];
    private final int[] reverbEffects = new int[4];
    private final int[] sendFilters = new int[4];
    private int directFilter = 0;
    private int directBlockFilter = 0;
    private int maxAuxSends = 0;
    private float lastSyncRevGain = Float.NaN;
    private float lastSyncRevBright = Float.NaN;
    private float lastSyncAtten = Float.NaN;
    public volatile boolean efxInitialized = false;

    public int getDirectBlockFilter() {
        return directBlockFilter;
    }

    public int getMaxAuxSends() {
        return maxAuxSends;
    }

    /**
     * OpenAL Soft 1.22.0 to 1.23.1 (shipped with Minecraft 1.21.1) produces ZERO reverb
     * on sources with AL_REFERENCE_DISTANCE == 0 (https://github.com/kcat/openal-soft/issues/943).
     */
    public static void applyReferenceDistanceWorkaround(int sourceId, float maxDistance) {
        if (sourceId <= 0 || !hasReferenceDistanceBug()) {
            return;
        }
        try {
            AL10.alSourcef(sourceId, AL10.AL_REFERENCE_DISTANCE, Math.max(0.5f, maxDistance * 0.5f));
        } catch (Throwable ignored) {
        }
    }

    public static boolean hasReferenceDistanceBug() {
        Boolean cached = referenceDistanceBug;
        if (cached == null) {
            try {
                String version = AL10.alGetString(AL10.AL_VERSION);
                cached = version != null && REFERENCE_DISTANCE_BUG_VERSION.matcher(version).find();
            } catch (Throwable ignored) {
                cached = Boolean.FALSE;
            }
            referenceDistanceBug = cached;
        }
        return cached;
    }

    public void initializeReverb() {
        try {
            long currentContext = ALC10.alcGetCurrentContext();
            if (currentContext == 0L) {
                return;
            }
            long currentDevice = ALC10.alcGetContextsDevice(currentContext);
            initializeReverb(currentContext, currentDevice);
        } catch (Throwable t) {
            SoundPhysicsPerfected.DEBUG_LOGGER.warn("Failed initializing OpenAL EFX: {}", t.toString());
        }
    }

    public void initializeReverb(long context, long device) {
        if (context == 0L || device == 0L) {
            return;
        }
        try {
            if (!ALC10.alcIsExtensionPresent(device, "ALC_EXT_EFX")) {
                SoundPhysicsPerfected.DEBUG_LOGGER.warn("OpenAL ALC_EXT_EFX extension not found; acoustic FX disabled.");
                return;
            }
            cleanupEFXResources();
            AL11.alGetError();

            maxAuxSends = Math.max(1, ALC10.alcGetInteger(device, EXTEfx.ALC_MAX_AUXILIARY_SENDS));
            SoundPhysicsPerfected.DEBUG_LOGGER.info(
                    "[USP OpenAL] Initializing 4-bus EAXReverb (maxAuxSends={}, version={}, refDistWorkaround={})",
                    maxAuxSends, AL10.alGetString(AL10.AL_VERSION), hasReferenceDistanceBug()
            );

            for (int i = 0; i < 4; i++) {
                auxFXSlots[i] = EXTEfx.alGenAuxiliaryEffectSlots();
                EXTEfx.alAuxiliaryEffectSloti(auxFXSlots[i], EXTEfx.AL_EFFECTSLOT_AUXILIARY_SEND_AUTO, AL11.AL_TRUE);

                reverbEffects[i] = EXTEfx.alGenEffects();
                EXTEfx.alEffecti(reverbEffects[i], EXTEfx.AL_EFFECT_TYPE, EXTEfx.AL_EFFECT_EAXREVERB);

                sendFilters[i] = EXTEfx.alGenFilters();
                EXTEfx.alFilteri(sendFilters[i], EXTEfx.AL_FILTER_TYPE, EXTEfx.AL_FILTER_LOWPASS);
            }

            directFilter = EXTEfx.alGenFilters();
            EXTEfx.alFilteri(directFilter, EXTEfx.AL_FILTER_TYPE, EXTEfx.AL_FILTER_LOWPASS);

            directBlockFilter = EXTEfx.alGenFilters();
            EXTEfx.alFilteri(directBlockFilter, EXTEfx.AL_FILTER_TYPE, EXTEfx.AL_FILTER_LOWPASS);
            EXTEfx.alFilterf(directBlockFilter, EXTEfx.AL_LOWPASS_GAIN, 0.0f);
            EXTEfx.alFilterf(directBlockFilter, EXTEfx.AL_LOWPASS_GAINHF, 0.0f);

            syncFourBusReverbParams();
            logALError("OpenAL 4-bus EFX init");
            efxInitialized = true;
        } catch (Throwable t) {
            SoundPhysicsPerfected.DEBUG_LOGGER.error("Failed to initialize 4-bus OpenAL EFX", t);
            efxInitialized = false;
        }
    }

    /**
     * Cheaply checks if reverb bus config sliders changed and updates the 4 OpenAL EFX effects on demand.
     */
    public void ensureReverbParamsSynced() {
        if (!efxInitialized) return;
        Config cfg = Config.getInstance();
        float revGain = cfg != null ? clamp(cfg.reverbGain > 0.0f ? cfg.reverbGain : 1.0f, 0.1f, 3.0f) : 1.0f;
        float revBright = cfg != null ? clamp(cfg.reverbBrightness > 0.0f ? cfg.reverbBrightness : 1.0f, 0.1f, 2.0f) : 1.0f;
        float atten = cfg != null ? clamp(cfg.attenuationFactor > 0.0f ? cfg.attenuationFactor : 1.0f, 0.1f, 2.0f) : 1.0f;
        if (revGain != lastSyncRevGain || revBright != lastSyncRevBright || atten != lastSyncAtten) {
            syncFourBusReverbParams();
        }
    }

    /**
     * Synchronizes the 4 multi-decay EAXReverb buses with current config (reverbGain, reverbBrightness, attenuationFactor).
     */
    public void syncFourBusReverbParams() {
        Config cfg = Config.getInstance();
        float revGain = cfg != null ? clamp(cfg.reverbGain > 0.0f ? cfg.reverbGain : 1.0f, 0.1f, 3.0f) : 1.0f;
        float revBright = cfg != null ? clamp(cfg.reverbBrightness > 0.0f ? cfg.reverbBrightness : 1.0f, 0.1f, 2.0f) : 1.0f;
        float atten = cfg != null ? clamp(cfg.attenuationFactor > 0.0f ? cfg.attenuationFactor : 1.0f, 0.1f, 2.0f) : 1.0f;
        lastSyncRevGain = revGain;
        lastSyncRevBright = revBright;
        lastSyncAtten = atten;
        float globalMult = 0.7f * revGain * 0.85f;

        // Bus 0: 0.15s tight early reflections
        applyBusEffect(0, 0.15f, 0.0f, 1.0f, 0.20f * globalMult, 0.99f, 0.6f * revBright,
                2.5f, 0.001f, 1.26f, 0.011f, 0.994f, 0.16f * atten);
        // Bus 1: 0.55s small/medium room
        applyBusEffect(1, 0.55f, 0.0f, 1.0f, 0.30f * globalMult, 0.99f, 0.7f * revBright,
                0.2f, 0.015f, 1.26f, 0.011f, 0.994f, 0.15f * atten);
        // Bus 2: 1.68s stone hall / medium cave
        applyBusEffect(2, 1.68f, 0.1f, 1.0f, 0.50f * globalMult, 0.99f, 0.7f * revBright,
                0.0f, 0.021f, 1.26f, 0.021f, 0.994f, 0.13f * atten);
        // Bus 3: 4.142s deep cavern / cathedral
        applyBusEffect(3, 4.142f, 0.5f, 1.0f, 0.40f * globalMult, 0.89f, 0.7f * revBright,
                0.0f, 0.025f, 1.26f, 0.021f, 0.994f, 0.11f * atten);
    }

    private void applyBusEffect(int bus, float decayTime, float density, float diffusion,
                                float gain, float gainHf, float decayHfRatio,
                                float reflectionsGain, float reflectionsDelay,
                                float lateReverbGain, float lateReverbDelay,
                                float airAbsorptionGainHf, float roomRolloff) {
        int fx = reverbEffects[bus];
        int slot = auxFXSlots[bus];
        if (fx == 0 || slot == 0) return;

        alEffectf(fx, AL_EAXREVERB_DENSITY, clamp(density, 0.0f, 1.0f));
        alEffectf(fx, AL_EAXREVERB_DIFFUSION, clamp(diffusion, 0.0f, 1.0f));
        alEffectf(fx, AL_EAXREVERB_GAIN, clamp(gain, 0.0f, 1.0f));
        alEffectf(fx, AL_EAXREVERB_GAINHF, clamp(gainHf, 0.0f, 1.0f));
        alEffectf(fx, AL_EAXREVERB_DECAY_TIME, clamp(decayTime, 0.1f, 20.0f));
        alEffectf(fx, AL_EAXREVERB_DECAY_HFRATIO, clamp(decayHfRatio, 0.1f, 2.0f));
        alEffectf(fx, AL_EAXREVERB_REFLECTIONS_GAIN, clamp(reflectionsGain, 0.0f, 3.16f));
        alEffectf(fx, AL_EAXREVERB_REFLECTIONS_DELAY, clamp(reflectionsDelay, 0.0f, 0.3f));
        alEffectf(fx, AL_EAXREVERB_LATE_REVERB_GAIN, clamp(lateReverbGain, 0.0f, 10.0f));
        alEffectf(fx, AL_EAXREVERB_LATE_REVERB_DELAY, clamp(lateReverbDelay, 0.0f, 0.1f));
        alEffectf(fx, AL_EAXREVERB_AIR_ABSORPTION_GAINHF, clamp(airAbsorptionGainHf, 0.892f, 1.0f));
        alEffectf(fx, AL_EAXREVERB_ROOM_ROLLOFF_FACTOR, clamp(roomRolloff, 0.0f, 10.0f));

        EXTEfx.alAuxiliaryEffectSloti(slot, EXTEfx.AL_EFFECTSLOT_EFFECT, fx);
    }

    /**
     * Applies full 4-bus EFX reverb sends, direct lowpass occlusion filter, and air absorption
     * to a single OpenAL source.
     */
    public void applyFullEnvironment(int sourceId,
                                     float directGain, float directCutoff,
                                     float sg0, float sg1, float sg2, float sg3,
                                     float sc0, float sc1, float sc2, float sc3,
                                     float airAbsorption) {
        if (!efxInitialized || sourceId <= 0) return;
        try {
            if (!EXTEfx.alIsAuxiliaryEffectSlot(auxFXSlots[0])) {
                initializeReverb();
                if (!efxInitialized) return;
            }
            if (maxAuxSends >= 4) {
                EXTEfx.alFilterf(sendFilters[0], EXTEfx.AL_LOWPASS_GAIN, clamp(sg0, 0.0f, 1.0f));
                EXTEfx.alFilterf(sendFilters[0], EXTEfx.AL_LOWPASS_GAINHF, clamp(sc0, 0.0f, 1.0f));
                AL11.alSource3i(sourceId, EXTEfx.AL_AUXILIARY_SEND_FILTER, auxFXSlots[0], 3, sendFilters[0]);
            }
            if (maxAuxSends >= 3) {
                EXTEfx.alFilterf(sendFilters[1], EXTEfx.AL_LOWPASS_GAIN, clamp(sg1, 0.0f, 1.0f));
                EXTEfx.alFilterf(sendFilters[1], EXTEfx.AL_LOWPASS_GAINHF, clamp(sc1, 0.0f, 1.0f));
                AL11.alSource3i(sourceId, EXTEfx.AL_AUXILIARY_SEND_FILTER, auxFXSlots[1], 2, sendFilters[1]);
            }
            if (maxAuxSends >= 2) {
                EXTEfx.alFilterf(sendFilters[2], EXTEfx.AL_LOWPASS_GAIN, clamp(sg2, 0.0f, 1.0f));
                EXTEfx.alFilterf(sendFilters[2], EXTEfx.AL_LOWPASS_GAINHF, clamp(sc2, 0.0f, 1.0f));
                AL11.alSource3i(sourceId, EXTEfx.AL_AUXILIARY_SEND_FILTER, auxFXSlots[2], 1, sendFilters[2]);
            }
            if (maxAuxSends >= 1) {
                EXTEfx.alFilterf(sendFilters[3], EXTEfx.AL_LOWPASS_GAIN, clamp(sg3, 0.0f, 1.0f));
                EXTEfx.alFilterf(sendFilters[3], EXTEfx.AL_LOWPASS_GAINHF, clamp(sc3, 0.0f, 1.0f));
                AL11.alSource3i(sourceId, EXTEfx.AL_AUXILIARY_SEND_FILTER, auxFXSlots[3], 0, sendFilters[3]);
            }

            if (directFilter != 0) {
                EXTEfx.alFilterf(directFilter, EXTEfx.AL_LOWPASS_GAIN, clamp(directGain, 0.0f, 1.0f));
                EXTEfx.alFilterf(directFilter, EXTEfx.AL_LOWPASS_GAINHF, clamp(directCutoff, 0.0f, 1.0f));
                AL11.alSourcei(sourceId, EXTEfx.AL_DIRECT_FILTER, directFilter);
            }

            AL11.alSourcef(sourceId, EXTEfx.AL_AIR_ABSORPTION_FACTOR, clamp(airAbsorption, 0.0f, 10.0f));
            Config dbgCfg = Config.getInstance();
            if (dbgCfg != null && dbgCfg.debug != com.redsmods.sound_physics_perfected.config.DebugType.OFF) {
                logALError("applyFullEnvironment(src=" + sourceId + ")");
            }
        } catch (Throwable ignored) {
        }
    }

    public void setDefaultEnvironment(int sourceId) {
        applyFullEnvironment(sourceId, 1.0f, 1.0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, 0.0f);
    }

    public void setSoundPosition(int sourceId, float x, float y, float z) {
        if (sourceId <= 0) return;
        try {
            AL11.alSource3f(sourceId, AL11.AL_POSITION, x, y, z);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Compatibility helper for Simple Voice Chat self-reverb and legacy call sites.
     */
    public void applyReverbToSource(int sourceId) {
        AcousticFrameSnapshot snap = com.redsmods.sound_physics_perfected.acoustic.mc.AcousticPipeline.getInstance().getLatestSnapshot();
        float enc = (snap != null && snap.valid) ? clamp(snap.listenerEnclosure, 0.0f, 1.0f) : 0.25f;
        applyFullEnvironment(sourceId, 1.0f, 1.0f,
                enc * 0.4f, enc * 0.6f, enc * 0.5f, enc * 0.3f,
                1.0f, 1.0f, 1.0f, 1.0f, 1.0f);
    }

    public void cleanupEFXResources() {
        try {
            for (int i = 0; i < 4; i++) {
                if (auxFXSlots[i] != 0) {
                    EXTEfx.alDeleteAuxiliaryEffectSlots(auxFXSlots[i]);
                    auxFXSlots[i] = 0;
                }
                if (reverbEffects[i] != 0) {
                    EXTEfx.alDeleteEffects(reverbEffects[i]);
                    reverbEffects[i] = 0;
                }
                if (sendFilters[i] != 0) {
                    EXTEfx.alDeleteFilters(sendFilters[i]);
                    sendFilters[i] = 0;
                }
            }
            if (directFilter != 0) {
                EXTEfx.alDeleteFilters(directFilter);
                directFilter = 0;
            }
            if (directBlockFilter != 0) {
                EXTEfx.alDeleteFilters(directBlockFilter);
                directBlockFilter = 0;
            }
        } catch (Throwable ignored) {
            for (int i = 0; i < 4; i++) {
                auxFXSlots[i] = 0;
                reverbEffects[i] = 0;
                sendFilters[i] = 0;
            }
            directFilter = 0;
            directBlockFilter = 0;
        } finally {
            efxInitialized = false;
        }
    }

    private static float clamp(float v, float min, float max) {
        return v < min ? min : (v > max ? max : v);
    }

    public static void logALError(String errorMessage) {
        int error = AL11.alGetError();
        if (error == AL11.AL_NO_ERROR) {
            return;
        }
        String errorName = switch (error) {
            case AL11.AL_INVALID_NAME -> "AL_INVALID_NAME";
            case AL11.AL_INVALID_ENUM -> "AL_INVALID_ENUM";
            case AL11.AL_INVALID_VALUE -> "AL_INVALID_VALUE";
            case AL11.AL_INVALID_OPERATION -> "AL_INVALID_OPERATION";
            case AL11.AL_OUT_OF_MEMORY -> "AL_OUT_OF_MEMORY";
            default -> Integer.toString(error);
        };
        SoundPhysicsPerfected.DEBUG_LOGGER.error("{}: OpenAL error {}", errorMessage, errorName);
    }
}
