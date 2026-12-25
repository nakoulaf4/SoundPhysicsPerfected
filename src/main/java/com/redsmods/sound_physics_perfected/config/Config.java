package com.redsmods.sound_physics_perfected.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.stream.JsonReader;
import com.redsmods.sound_physics_perfected.ReverbHelpers.LegacyReverb;
import com.redsmods.sound_physics_perfected.SoundPhysicsPerfected;
import dev.isxander.yacl3.config.v2.api.SerialEntry;
import dev.isxander.yacl3.config.v2.api.autogen.*;
import dev.isxander.yacl3.config.v2.api.autogen.Boolean;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public class Config {
    private static final Gson FALLBACK_GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final boolean YACL_PRESENT = detectYacl();
    private static volatile boolean usingYacl = false;
    private static volatile Config fallbackInstance = null;

    private static boolean detectYacl() {
        try {
            ClassLoader cl = Config.class.getClassLoader();
            Class.forName("dev.isxander.yacl3.config.v2.api.ConfigClassHandler", false, cl);
            Class.forName("org.quiltmc.parsers.json.gson.GsonWriter", false, cl);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean hasConfigScreen() {
        return YACL_PRESENT && usingYacl;
    }

    public static synchronized void load() {
        if (YACL_PRESENT) {
            try {
                YaclConfigBridge.load();
                usingYacl = true;
                return;
            } catch (Throwable t) {
                SoundPhysicsPerfected.DEBUG_LOGGER.warn("YACL config unavailable ({}), using standalone JSON config.", t.toString());
                usingYacl = false;
            }
        }
        fallbackInstance = loadStandalone();
    }

    public static synchronized void save() {
        if (usingYacl) {
            try {
                YaclConfigBridge.save();
                return;
            } catch (Throwable t) {
                SoundPhysicsPerfected.DEBUG_LOGGER.warn("Failed saving via YACL ({}), falling back to standalone JSON.", t.toString());
                usingYacl = false;
            }
        }
        saveStandalone(getInstance());
    }

    public static Screen configScreen(@Nullable Screen parent) {
        if (usingYacl) {
            try {
                return YaclConfigBridge.createScreen(parent);
            } catch (Throwable t) {
                SoundPhysicsPerfected.DEBUG_LOGGER.warn("Failed opening YACL config screen: {}", t.toString());
            }
        }
        return parent;
    }

    public static Config getInstance() {
        if (usingYacl) {
            return YaclConfigBridge.instance();
        }
        Config inst = fallbackInstance;
        if (inst == null) {
            synchronized (Config.class) {
                inst = fallbackInstance;
                if (inst == null) {
                    load();
                    inst = usingYacl ? YaclConfigBridge.instance() : fallbackInstance;
                }
            }
        }
        return inst != null ? inst : new Config();
    }

    private static Path resolveStandaloneConfigPath() {
        Path gameDir;
        try {
            Minecraft mc = Minecraft.getInstance();
            gameDir = (mc != null && mc.gameDirectory != null) ? mc.gameDirectory.toPath() : Path.of(".");
        } catch (Throwable ignored) {
            gameDir = Path.of(".");
        }
        Path cfgDir = gameDir.resolve("config");
        Path json5 = cfgDir.resolve("UnboundSoundPhysics.json5");
        if (Files.isRegularFile(json5)) {
            return json5;
        }
        return cfgDir.resolve("UnboundSoundPhysics.json");
    }

    private static Config loadStandalone() {
        Path path = resolveStandaloneConfigPath();
        if (Files.isRegularFile(path)) {
            try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                JsonReader jr = new JsonReader(reader);
                jr.setLenient(true);
                Config parsed = FALLBACK_GSON.fromJson(jr, Config.class);
                if (parsed != null) {
                    if (parsed.acousticBackend == null) parsed.acousticBackend = AcousticBackendMode.AUTO;
                    if (parsed.attenuationType == null) parsed.attenuationType = RedsAttenuationType.VERCIDIUM_LINEAR;
                    if (parsed.debug == null) parsed.debug = DebugType.OFF;
                    if (parsed.reverbTuning == null) parsed.reverbTuning = DebugType.OFF;
                    if (parsed.legacyReverb == null) parsed.legacyReverb = LegacyReverb.MODERN;
                    if (parsed.soundBlacklist == null) parsed.soundBlacklist = new ArrayList<>();
                    if (parsed.soundTickBlacklist == null) parsed.soundTickBlacklist = new ArrayList<>();
                    return parsed;
                }
            } catch (Throwable t) {
                SoundPhysicsPerfected.DEBUG_LOGGER.warn("Failed reading {}, using defaults: {}", path, t.toString());
            }
        }
        Config defaults = new Config();
        saveStandalone(defaults);
        return defaults;
    }

    private static void saveStandalone(Config cfg) {
        if (cfg == null) return;
        Path path = resolveStandaloneConfigPath();
        try {
            Files.createDirectories(path.getParent());
            try (Writer writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
                FALLBACK_GSON.toJson(cfg, writer);
            }
        } catch (IOException e) {
            SoundPhysicsPerfected.DEBUG_LOGGER.warn("Failed saving config to {}: {}", path, e.getMessage());
        }
    }

    @AutoGen(category = "general", group = "engine")
    @EnumCycler
    @CustomDescription("yacl3.config.unbound_sound_physics:config.acousticBackend.description")
    @SerialEntry public AcousticBackendMode acousticBackend = AcousticBackendMode.AUTO;

    @AutoGen(category = "general", group = "engine")
    @Boolean(formatter = Boolean.Formatter.ON_OFF, colored = true)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.showF3Overlay.description")
    @SerialEntry public boolean showF3Overlay = true;

    // Realistic Multi-Bus Acoustic Physics (SPR-calibrated defaults, editable in YACL)
    @AutoGen(category = "general", group = "engine")
    @FloatSlider(min = 0.1f, max = 3.0f, step = 0.05f)
    @SerialEntry public float reverbGain = 1.0f;

    @AutoGen(category = "general", group = "engine")
    @FloatSlider(min = 0.1f, max = 2.0f, step = 0.05f)
    @SerialEntry public float reverbBrightness = 1.0f;

    @AutoGen(category = "general", group = "engine")
    @FloatSlider(min = 0.2f, max = 8.0f, step = 0.1f)
    @SerialEntry public float reverbDistance = 1.5f;

    @SerialEntry public float reverbAttenuationDistance = 0.0f;

    @AutoGen(category = "general", group = "engine")
    @FloatSlider(min = 0.1f, max = 4.0f, step = 0.05f)
    @SerialEntry public float blockAbsorption = 1.0f;

    @AutoGen(category = "general", group = "engine")
    @FloatSlider(min = 0.0f, max = 2.0f, step = 0.05f)
    @SerialEntry public float occlusionVariation = 0.35f;

    @SerialEntry public float maxOcclusion = 64.0f;
    @SerialEntry public float nonFullBlockOcclusionFactor = 0.25f;

    @AutoGen(category = "general", group = "engine")
    @FloatSlider(min = 0.0f, max = 5.0f, step = 0.1f)
    @SerialEntry public float airAbsorption = 1.0f;

    @AutoGen(category = "general", group = "engine")
    @FloatSlider(min = 0.0f, max = 1.0f, step = 0.05f)
    @SerialEntry public float underwaterFilter = 0.9f;

    @AutoGen(category = "general", group = "engine")
    @FloatSlider(min = 0.1f, max = 1.5f, step = 0.05f)
    @SerialEntry public float attenuationFactor = 1.0f;

    @AutoGen(category = "general", group = "engine")
    @IntSlider(min = 8, max = 64, step = 4)
    @SerialEntry public int sourceRays = 32;

    @AutoGen(category = "general", group = "engine")
    @IntSlider(min = 1, max = 8, step = 1)
    @SerialEntry public int sourceBounces = 4;

    @AutoGen(category = "general", group = "engine")
    @Boolean(formatter = Boolean.Formatter.ON_OFF, colored = true)
    @SerialEntry public boolean soundDirectionEvaluation = true;

    @SerialEntry public boolean redirectNonOccludedSounds = false;

    @AutoGen(category = "general", group = "engine")
    @Boolean(formatter = Boolean.Formatter.ON_OFF, colored = true)
    @SerialEntry public boolean updateMovingSounds = true;

    @SerialEntry public int soundUpdateInterval = 4;
    @SerialEntry public boolean evaluateAmbientSounds = false;

    // Original settings
    @AutoGen(category = "general", group = "main")
    @IntField(min = 0, max = 2000)
    @FormatTranslation("unbound_sound_physics.config.unit.rays")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.raysCast.description")
    @SerialEntry public int raysCast = 200;

    @AutoGen(category = "general", group = "main")
    @IntSlider(min = 0, max = 16, step = 1)
    @FormatTranslation("unbound_sound_physics.config.unit.rays")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.raysBounced.description")
    @SerialEntry public int raysBounced = 3;

    @AutoGen(category = "general", group = "main")
    @IntSlider(min = 2, max = 16, step = 1)
    @FormatTranslation("unbound_sound_physics.config.unit.chunks")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.maxRayLength.description")
    @SerialEntry public int maxRayLength = 4; // chunks

    @AutoGen(category = "general", group = "main")
    @IntSlider(min = -1, max = 1000, step = 10)
    @FormatTranslation("unbound_sound_physics.config.unit.blocks")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.procRange.description")
    @SerialEntry public int procRange = 200; // blocks

    @AutoGen(category = "general", group = "main")
    @FloatSlider(min = 0, max = 10, step = 0.1f)
    @FormatTranslation("unbound_sound_physics.config.unit.multiplier")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.volumeMultiplier.description")
    @SerialEntry public float volumeMultiplier = 1;

    @AutoGen(category = "general", group = "main")
    @IntSlider(min = 0, max = 20, step = 1)
    @FormatTranslation("unbound_sound_physics.config.unit.ticks")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.tickRate.description")
    @SerialEntry public int tickRate = 10; // once every 2 ticks bc i want poor people's pcs to burn

    @AutoGen(category = "general", group = "permeation")
    @Boolean(formatter = Boolean.Formatter.ON_OFF, colored = true)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.permeation.description")
    @SerialEntry public boolean permeation = true;

    @AutoGen(category = "general", group = "permeation")
    @DoubleSlider(min = 0.01, max = 2, step = 0.05)
    @FormatTranslation("unbound_sound_physics.config.unit.blocks")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.permeationStepSize.description")
    @SerialEntry public double permeationStepSize = 0.0625; // changed to 1/16 of a block bc u don't *need* 0.01 precision lets be so fr

    @AutoGen(category = "general", group = "permeation")
    @Boolean(formatter = Boolean.Formatter.ON_OFF, colored = true)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.useExplosionResistance.description")
    @SerialEntry public boolean useExplosionResistance = true;

    @AutoGen(category = "general", group = "main")
    @EnumCycler
    @CustomDescription("yacl3.config.unbound_sound_physics:config.attenuationType.description")
    @SerialEntry public RedsAttenuationType attenuationType = RedsAttenuationType.VERCIDIUM_LINEAR;

    @AutoGen(category = "general", group = "permeation")
    @DoubleSlider(min = 1, max = 10, step = 0.1)
    @FormatTranslation("unbound_sound_physics.config.unit.blocks")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.maxBlocksPermeated.description")
    @SerialEntry public double maxBlocksPermeated = 3;

    @AutoGen(category = "general", group = "permeation")
    @DoubleSlider(min = 0.001, max = 1, step = 0.01)
    @FormatTranslation("unbound_sound_physics.config.unit.multiplier")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.permeationAbsorption.description")
    @SerialEntry public double permeationAbsorption = 0.4;

    @AutoGen(category = "general", group = "permeation")
    @Boolean(formatter = Boolean.Formatter.ON_OFF, colored = true)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.barrierAsAir.description")
    @SerialEntry public boolean barrierAsAir = true;

    @AutoGen(category = "general", group = "permeation")
    @Boolean(formatter = Boolean.Formatter.ON_OFF, colored = true)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.disableFXOnUI.description")
    @SerialEntry public boolean disableFXOnUI = false;

    @AutoGen(category = "general", group = "main")
    @DoubleSlider(min = 0.001, max = 1, step = 0.01)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.bounceAbsorptionMultiplier.description")
    @SerialEntry public double bounceAbsorptionMultiplier = 0.9;

    @AutoGen(category = "general", group = "main")
    @Boolean(formatter = Boolean.Formatter.ON_OFF, colored = true)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.shortcutDirectionality.description")
    @SerialEntry public boolean shortcutDirectionality = true; // bugs are now fixed.
    @AutoGen(category = "general", group = "main")
    @IntField(min = 0)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.maxSounds.description")
    @SerialEntry public int maxSounds = 100;

    @AutoGen(category = "blacklist", group = "main")
    @EnumCycler
    @CustomDescription("yacl3.config.unbound_sound_physics:config.debug.description")
    @SerialEntry public DebugType debug = DebugType.OFF;

    @AutoGen(category = "blacklist")
    @ListGroup(valueFactory = YaclConfigBridge.StringValueFactory.class, controllerFactory = YaclConfigBridge.StringControllerFactory.class)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.soundBlacklist.description")
    @SerialEntry public List<String> soundBlacklist = new ArrayList<>();

    @AutoGen(category = "blacklist")
    @ListGroup(valueFactory = YaclConfigBridge.StringValueFactory.class, controllerFactory = YaclConfigBridge.StringControllerFactory.class)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.soundTickBlacklist.description")
    @SerialEntry public List<String> soundTickBlacklist = new ArrayList<>();

    // === REVERB TUNING CONSTANTS ===
    // Global Controls

    @AutoGen(category = "reverb_tuning", group = "main")
    @Boolean(formatter = Boolean.Formatter.ON_OFF, colored = true)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.reverb.description")
    @SerialEntry public boolean reverb = true;

    @AutoGen(category = "reverb_tuning", group = "main")
    @EnumCycler
    @CustomDescription("yacl3.config.unbound_sound_physics:config.reverbTuning.description")
    @SerialEntry public DebugType reverbTuning = DebugType.OFF;

    @AutoGen(category = "reverb_tuning", group = "main")
    @EnumCycler
    @CustomDescription("yacl3.config.unbound_sound_physics:config.legacyReverb.description")
    @SerialEntry public LegacyReverb legacyReverb = LegacyReverb.MODERN;

    @AutoGen(category = "reverb_tuning", group = "main")
    @Boolean(formatter = Boolean.Formatter.ON_OFF, colored = true)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.experimentalReverb.description")
    @SerialEntry public boolean experimentalReverb = true;

    @AutoGen(category = "reverb_tuning", group = "global")
    @FloatField(min = 0, max = 10000)
    @FormatTranslation("unbound_sound_physics.config.unit.multiplier")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.globalReverbIntensity.description")
    @SerialEntry public float globalReverbIntensity = 2.0f;

    @AutoGen(category = "reverb_tuning", group = "global")
    @FloatField(min = 0, max = 10000)
    @FormatTranslation("unbound_sound_physics.config.unit.multiplier")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.indoorBias.description")
    @SerialEntry public float indoorBias = 2.0f;

    @AutoGen(category = "reverb_tuning", group = "global")
    @FloatField(min = 0, max = 10000)
    @FormatTranslation("unbound_sound_physics.config.unit.multiplier")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.outdoorBias.description")
    @SerialEntry public float outdoorBias = 0.2f;

    @AutoGen(category = "reverb_tuning", group = "global")
    @FloatField(min = 0, max = 10000)
    @FormatTranslation("unbound_sound_physics.config.unit.multiplier")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.smallRoomEmphasis.description")
    @SerialEntry public float smallRoomEmphasis = 1.0f;

    @AutoGen(category = "reverb_tuning", group = "global")
    @FloatField(min = 0, max = 10000)
    @FormatTranslation("unbound_sound_physics.config.unit.multiplier")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.largeRoomEmphasis.description")
    @SerialEntry public float largeRoomEmphasis = 1.0f;

    // Distance & Attenuation
    @AutoGen(category = "reverb_tuning", group = "distance_and_attenuation")
    @FloatField(min = 0, max = 10000)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.distanceAttenuationLinear.description")
    @SerialEntry public float distanceAttenuationLinear = 0.0f;

    @AutoGen(category = "reverb_tuning", group = "distance_and_attenuation")
    @FloatField(min = 0, max = 10000)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.distanceAttenuationQuadratic.description")
    @SerialEntry public float distanceAttenuationQuadratic = 0.0f;

    @AutoGen(category = "reverb_tuning", group = "distance_and_attenuation")
    @FloatField(min = 0, max = 10000)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.airAbsorptionRate.description")
    @SerialEntry public float airAbsorptionRate = 0.003f;

    @AutoGen(category = "reverb_tuning", group = "distance_and_attenuation")
    @FloatField(min = 0, max = 10000)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.minAirAbsorption.description")
    @SerialEntry public float minAirAbsorption = 0.1f;

    // Room Size & Volume
    @AutoGen(category = "reverb_tuning", group = "room_size_and_volume")
    @FloatField(min = 0, max = 10000)
    @FormatTranslation("unbound_sound_physics.config.unit.multiplier")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.roomVolumeMultiplier.description")
    @SerialEntry public float roomVolumeMultiplier = 0.7f;

    @AutoGen(category = "reverb_tuning", group = "room_size_and_volume")
    @FloatField(min = 0, max = 10000)
    @FormatTranslation("unbound_sound_physics.config.unit.multiplier")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.surfaceAreaMultiplier.description")
    @SerialEntry public float surfaceAreaMultiplier = 6.0f;

    @AutoGen(category = "reverb_tuning", group = "room_size_and_volume")
    @FloatField(min = 0, max = 10000)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.roomComplexityDivisor.description")
    @SerialEntry public float roomComplexityDivisor = 2.0f;

    // Reverb Timing
    @AutoGen(category = "reverb_tuning", group = "reverb_timing")
    @FloatField(min = 0, max = 10000)
    @FormatTranslation("unbound_sound_physics.config.unit.multiplier")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.lateReverbDelayMultiplier.description")
    @SerialEntry public float lateReverbDelayMultiplier = 1.5f;

    @AutoGen(category = "reverb_tuning", group = "reverb_timing")
    @FloatField(min = 0, max = 10000)
    @FormatTranslation("unbound_sound_physics.config.unit.meters_per_second")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.soundSpeed.description")
    @SerialEntry public float soundSpeed = 343.0f;

    // Gain & Strength
    @AutoGen(category = "reverb_tuning", group = "gain_and_strength")
    @FloatField(min = 0, max = 10000)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.baseReverbGain.description")
    @SerialEntry public float baseReverbGain = 0.1f;

    @AutoGen(category = "reverb_tuning", group = "gain_and_strength")
    @FloatField(min = 0, max = 10000)
    @FormatTranslation("unbound_sound_physics.config.unit.multiplier")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.reverbGainMultiplier.description")
    @SerialEntry public float reverbGainMultiplier = 0.4f;

    @AutoGen(category = "reverb_tuning", group = "gain_and_strength")
    @FloatField(min = 0, max = 10000)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.maxOverallGain.description")
    @SerialEntry public float maxOverallGain = 1f;

    @AutoGen(category = "reverb_tuning", group = "gain_and_strength")
    @FloatField(min = 0, max = 10000)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.sendFilterHfReduction.description")
    @SerialEntry public float sendFilterHfReduction = 0.7f;

    // Diffusion & Density
    @AutoGen(category = "reverb_tuning", group = "diffusion")
    @FloatField(min = 0, max = 1)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.minDiffusion.description")
    @SerialEntry public float minDiffusion = 0.3f;

    @AutoGen(category = "reverb_tuning", group = "diffusion")
    @FloatField(min = 0, max = 1)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.maxDiffusion.description")
    @SerialEntry public float maxDiffusion = 0.95f;

    @AutoGen(category = "reverb_tuning", group = "density")
    @FloatField(min = 0, max = 1)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.minDensity.description")
    @SerialEntry public float minDensity = 0.3f;

    @AutoGen(category = "reverb_tuning", group = "density")
    @FloatField(min = 0, max = 10000)
    @FormatTranslation("unbound_sound_physics.config.unit.multiplier")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.densityRoomSizeFactor.description")
    @SerialEntry public float densityRoomSizeFactor = 100.0f;

    // Frequency Response
    @AutoGen(category = "reverb_tuning", group = "frequency_response")
    @FloatField(min = 0, max = 10000)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.dynamicAbsorptionLfFactor.description")
    @SerialEntry public float dynamicAbsorptionLfFactor = 3f;

    @AutoGen(category = "reverb_tuning", group = "frequency_response")
    @FloatField(min = 0, max = 10000)
    @FormatTranslation("unbound_sound_physics.config.unit.multiplier")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.decayLfMultiplier.description")
    @SerialEntry public float decayLfMultiplier = 1.2f;

    @AutoGen(category = "reverb_tuning", group = "frequency_response")
    @FloatField(min = 0, max = 10000)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.outdoorHfLeak.description")
    @SerialEntry public float outdoorHfLeak = 0.7f;

    // Echo & Modulation
    @AutoGen(category = "reverb_tuning", group = "echo")
    @FloatField(min = 0, max = 10000)
    @FormatTranslation("unbound_sound_physics.config.unit.multiplier")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.echoTimeMultiplier.description")
    @SerialEntry public float echoTimeMultiplier = 0.002f;

    @AutoGen(category = "reverb_tuning", group = "echo")
    @FloatField(min = 0, max = 10000)
    @FormatTranslation("unbound_sound_physics.config.unit.multiplier")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.echoDepthMultiplier.description")
    @SerialEntry public float echoDepthMultiplier = 0.1f;

    @AutoGen(category = "reverb_tuning", group = "modulation")
    @FloatField(min = 0, max = 10000)
    @FormatTranslation("unbound_sound_physics.config.unit.multiplier")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.modulationTimeMultiplier.description")
    @SerialEntry public float modulationTimeMultiplier = 0.01f;

    @AutoGen(category = "reverb_tuning", group = "modulation")
    @FloatField(min = 0, max = 10000)
    @FormatTranslation("unbound_sound_physics.config.unit.multiplier")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.modulationDepthMultiplier.description")
    @SerialEntry public float modulationDepthMultiplier = 0.1f;

    // Frequency References
    @AutoGen(category = "reverb_tuning", group = "frequency_references")
    @FloatField(min = 0, max = 10000)
    @FormatTranslation("unbound_sound_physics.config.unit.hertz")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.baseHfReference.description")
    @SerialEntry public float baseHfReference = 5000.0f;

    @AutoGen(category = "reverb_tuning", group = "frequency_references")
    @FloatField(min = 0, max = 10000)
    @FormatTranslation("unbound_sound_physics.config.unit.multiplier")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.hfRoomSizeFactor.description")
    @SerialEntry public float hfRoomSizeFactor = 20.0f;

    @AutoGen(category = "reverb_tuning", group = "frequency_references")
    @FloatField(min = 0, max = 10000)
    @FormatTranslation("unbound_sound_physics.config.unit.hertz")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.baseLfReference.description")
    @SerialEntry public float baseLfReference = 250.0f;

    @AutoGen(category = "reverb_tuning", group = "frequency_references")
    @FloatField(min = 0, max = 10000)
    @FormatTranslation("unbound_sound_physics.config.unit.multiplier")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.lfRoomSizeFactor.description")
    @SerialEntry public float lfRoomSizeFactor = 2.0f;

    // Rolloff
    @AutoGen(category = "reverb_tuning", group = "rolloff")
    @FloatField(min = 0, max = 10000)
    @FormatTranslation("unbound_sound_physics.config.unit.multiplier")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.roomRolloffSizeFactor.description")
    @SerialEntry public float roomRolloffSizeFactor = 50.0f;

    // RT60 Calculation
    @AutoGen(category = "reverb_tuning", group = "rt60")
    @FloatField(min = 0, max = 10000)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.rt60SabineConstant.description")
    @SerialEntry public float rt60SabineConstant = 0.161f;

    @AutoGen(category = "reverb_tuning", group = "rt60")
    @FloatField(min = 0, max = 10000)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.minTotalAbsorption.description")
    @SerialEntry public float minTotalAbsorption = 0.1f;

    // Interpolation Weights
    @AutoGen(category = "reverb_tuning", group = "interpolation_weights")
    @FloatField(min = 0, max = 10000)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.diffusionComplexityWeight.description")
    @SerialEntry public float diffusionComplexityWeight = 1.0f;

    @AutoGen(category = "reverb_tuning", group = "interpolation_weights")
    @FloatField(min = 0, max = 10000)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.diffusionEnclosureWeight.description")
    @SerialEntry public float diffusionEnclosureWeight = 1.0f;

    @AutoGen(category = "reverb_tuning", group = "interpolation_weights")
    @FloatField(min = 0, max = 10000)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.diffusionReverbWeight.description")
    @SerialEntry public float diffusionReverbWeight = 1.0f;

    @AutoGen(category = "voicechat", group = "main")
    @Boolean(formatter = Boolean.Formatter.ON_OFF, colored = true)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.voicechatReverb.description")
    @SerialEntry public boolean voicechatReverb = true;

    @AutoGen(category = "voicechat", group = "main")
    @Boolean(formatter = Boolean.Formatter.ON_OFF, colored = true)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.voicechatReverbSelf.description")
    @SerialEntry public boolean voicechatReverbSelf = false;

    @AutoGen(category = "voicechat", group = "main")
    @Boolean(formatter = Boolean.Formatter.ON_OFF, colored = true)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.voicechatMuffle.description")
    @SerialEntry public boolean voicechatMuffle = true;

    @AutoGen(category = "voicechat", group = "main")
    @Boolean(formatter = Boolean.Formatter.ON_OFF, colored = true)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.voicechatMuffleVolume.description")
    @SerialEntry public boolean voicechatMuffleVolume = true;

    // Doppler things
    @AutoGen(category = "general", group = "doppler")
    @Boolean(formatter = Boolean.Formatter.ON_OFF, colored = true)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.doppler.description")
    @SerialEntry public boolean doppler = true;

    @AutoGen(category = "general", group = "doppler")
    @FloatSlider(min = 0, max = 10, step = 0.05f)
    @FormatTranslation("unbound_sound_physics.config.unit.multiplier")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.dopplerStrength.description")
    @SerialEntry public float dopplerStrength = 1.0f;

    @AutoGen(category = "general", group = "doppler")
    @FloatSlider(min = 0, max = 24, step = 1f)
    @FormatTranslation("unbound_sound_physics.config.unit.semitones")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.dopplerMaxSemitones.description")
    @SerialEntry public float dopplerMaxSemitones = 12f;

    @AutoGen(category = "general", group = "doppler")
    @IntSlider(min = 0, max = 500, step = 10)
    @FormatTranslation("unbound_sound_physics.config.unit.milliseconds")
    @CustomDescription("yacl3.config.unbound_sound_physics:config.dopplerSmoothingMs.description")
    @SerialEntry public int dopplerSmoothingMs = 100;

    @AutoGen(category = "general", group = "doppler")
    @Boolean(formatter = Boolean.Formatter.ON_OFF, colored = true)
    @CustomDescription("yacl3.config.unbound_sound_physics:config.dopplerDebug.description")
    @SerialEntry public boolean dopplerDebug = false;
}
