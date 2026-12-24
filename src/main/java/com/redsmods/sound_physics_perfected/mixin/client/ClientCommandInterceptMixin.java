package com.redsmods.sound_physics_perfected.mixin.client;

import com.redsmods.sound_physics_perfected.acoustic.mc.AcousticMaterialClassifier;
import com.redsmods.sound_physics_perfected.acoustic.mc.AcousticPipeline;
import com.redsmods.sound_physics_perfected.config.AcousticBackendMode;
import com.redsmods.sound_physics_perfected.config.Config;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Locale;

/**
 * Loader-agnostic client diagnostic command handler:
 *   /spp             or /spp status        - prints backend, tick time, loaded sections, cache hit rate, sources
 *   /spp backend <auto|native|java>        - switches active backend at runtime
 *   /spp overlay                           - toggles F3 diagnostic overlay
 *   /spp reload                            - invalidates block acoustic cache and reloads backend
 */
@Mixin(ClientPacketListener.class)
public abstract class ClientCommandInterceptMixin {

    @Inject(method = "sendCommand(Ljava/lang/String;)V", at = @At("HEAD"), cancellable = true, require = 0)
    private void spp$interceptClientCommand(String command, CallbackInfo ci) {
        if (command == null) return;
        String trimmed = command.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (!lower.equals("usp") && !lower.startsWith("usp ") && !lower.equals("spp") && !lower.startsWith("spp ")) {
            return;
        }
        ci.cancel();

        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return;

        String[] parts = trimmed.split("\\s+");
        String sub = parts.length > 1 ? parts[1].toLowerCase(Locale.ROOT) : "status";
        Config cfg = Config.getInstance();
        AcousticPipeline pipeline = AcousticPipeline.getInstance();

        switch (sub) {
            case "status" -> mc.player.displayClientMessage(Component.literal(pipeline.formatDetailedStatus()), false);
            case "overlay" -> {
                cfg.showF3Overlay = !cfg.showF3Overlay;
                Config.CONFIG.save();
                mc.player.displayClientMessage(Component.literal("[USP] F3 overlay: " + (cfg.showF3Overlay ? "ON" : "OFF")), false);
            }
            case "reload" -> {
                AcousticMaterialClassifier.invalidateCache();
                pipeline.requestBackendReload();
                mc.player.displayClientMessage(Component.literal("[USP] Reloaded acoustic engine & invalidated block cache."), false);
            }
            case "backend" -> {
                if (parts.length < 3) {
                    mc.player.displayClientMessage(Component.literal("[USP] Current backend mode: " + cfg.acousticBackend + " (active: " + pipeline.getActiveBackendLabel() + "). Usage: /usp backend <auto|native|java>"), false);
                    return;
                }
                switch (parts[2].toLowerCase(Locale.ROOT)) {
                    case "auto" -> cfg.acousticBackend = AcousticBackendMode.AUTO;
                    case "native", "native_only", "rust" -> cfg.acousticBackend = AcousticBackendMode.NATIVE_ONLY;
                    case "java", "java_only", "fallback" -> cfg.acousticBackend = AcousticBackendMode.JAVA_ONLY;
                    default -> {
                        mc.player.displayClientMessage(Component.literal("[USP] Unknown backend: " + parts[2] + ". Use auto, native, or java."), false);
                        return;
                    }
                }
                Config.CONFIG.save();
                pipeline.requestBackendReload();
                mc.player.displayClientMessage(Component.literal("[USP] Switched backend mode to " + cfg.acousticBackend + "."), false);
            }
            default -> mc.player.displayClientMessage(Component.literal("[USP] Commands: /usp status | /usp backend <auto|native|java> | /usp overlay | /usp reload"), false);
        }
    }
}
