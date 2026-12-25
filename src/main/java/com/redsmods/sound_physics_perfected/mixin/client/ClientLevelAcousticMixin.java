package com.redsmods.sound_physics_perfected.mixin.client;

import com.redsmods.sound_physics_perfected.acoustic.mc.AcousticPipeline;
import com.redsmods.sound_physics_perfected.acoustic.mc.ClientWorldBridge;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientLevel.class)
public abstract class ClientLevelAcousticMixin {

    @Inject(method = "onChunkLoaded(Lnet/minecraft/world/level/ChunkPos;)V", at = @At("TAIL"))
    private void spp$onChunkLoaded(ChunkPos chunkPos, CallbackInfo ci) {
        ClientWorldBridge.onChunkLoaded((ClientLevel) (Object) this, chunkPos);
    }

    @Inject(method = "unload(Lnet/minecraft/world/level/chunk/LevelChunk;)V", at = @At("HEAD"))
    private void spp$onChunkUnload(LevelChunk chunk, CallbackInfo ci) {
        ClientWorldBridge.onChunkUnloaded((ClientLevel) (Object) this, chunk);
    }

    @Inject(method = "sendBlockUpdated(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/block/state/BlockState;I)V", at = @At("TAIL"))
    private void spp$onSendBlockUpdated(BlockPos pos, BlockState oldState, BlockState newState, int flags, CallbackInfo ci) {
        ClientWorldBridge.onBlockUpdated((ClientLevel) (Object) this, pos, newState);
    }

    @Inject(method = "setBlocksDirty(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/block/state/BlockState;)V", at = @At("TAIL"))
    private void spp$onBlockUpdated(BlockPos pos, BlockState oldState, BlockState newState, CallbackInfo ci) {
        ClientWorldBridge.onBlockUpdated((ClientLevel) (Object) this, pos, newState);
    }

    @Inject(method = "setSectionDirtyWithNeighbors(III)V", at = @At("TAIL"))
    private void spp$onSectionDirty(int sectionX, int sectionY, int sectionZ, CallbackInfo ci) {
        ClientWorldBridge.onSectionDirty((ClientLevel) (Object) this, sectionX, sectionY, sectionZ);
    }

    //? if >=1.21.6 {
    /*@Inject(method = "disconnect(Lnet/minecraft/network/chat/Component;)V", at = @At("HEAD"))
    private void spp$onDisconnect(net.minecraft.network.chat.Component reason, CallbackInfo ci) {
        AcousticPipeline.getInstance().clearListenerState();
        ClientWorldBridge.onWorldDisconnect();
    }
    *///?} else {
    @Inject(method = "disconnect()V", at = @At("HEAD"))
    private void spp$onDisconnect(CallbackInfo ci) {
        AcousticPipeline.getInstance().clearListenerState();
        ClientWorldBridge.onWorldDisconnect();
    }
    //?}
}
