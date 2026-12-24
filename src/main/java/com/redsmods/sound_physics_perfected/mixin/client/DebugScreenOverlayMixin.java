package com.redsmods.sound_physics_perfected.mixin.client;

import com.redsmods.sound_physics_perfected.acoustic.mc.AcousticPipeline;
import com.redsmods.sound_physics_perfected.config.Config;
import net.minecraft.client.gui.components.DebugScreenOverlay;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

@Mixin(DebugScreenOverlay.class)
public abstract class DebugScreenOverlayMixin {

    //? if >=1.21.9 {
    /*@Inject(method = "renderLines(Lnet/minecraft/client/gui/GuiGraphics;Ljava/util/List;Z)V", at = @At("HEAD"), require = 0)
    private void spp$appendF3Diagnostics(net.minecraft.client.gui.GuiGraphics gui, List<String> lines, boolean leftSide, org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        if (!leftSide || lines == null) return;
        Config cfg = Config.getInstance();
        if (cfg != null && cfg.showF3Overlay) {
            lines.add(AcousticPipeline.getInstance().formatF3Line());
        }
    }
    *///?} else {
    @Inject(method = "getGameInformation()Ljava/util/List;", at = @At("RETURN"), require = 0)
    private void spp$appendF3Diagnostics(CallbackInfoReturnable<List<String>> cir) {
        Config cfg = Config.getInstance();
        if (cfg != null && cfg.showF3Overlay) {
            List<String> lines = cir.getReturnValue();
            if (lines != null) {
                lines.add(AcousticPipeline.getInstance().formatF3Line());
            }
        }
    }
    //?}
}
