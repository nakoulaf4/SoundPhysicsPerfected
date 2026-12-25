package com.redsmods.sound_physics_perfected.mixin.client;

import com.mojang.blaze3d.audio.Library;
import org.lwjgl.openal.EXTEfx;
import org.lwjgl.system.MemoryStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArgs;
import org.spongepowered.asm.mixin.injection.invoke.arg.Args;

import java.nio.IntBuffer;
import java.util.Arrays;

/**
 * Requests 4 OpenAL Soft EFX auxiliary sends when creating the audio context so
 * Unbound Sound Physics can drive all 4 multi-decay reverb buses (0.15s / 0.55s / 1.68s / 4.14s)
 * simultaneously for every sound source.
 */
@Mixin(value = Library.class)
public class LibraryMixin {

    @ModifyArgs(
            method = "init",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/openal/ALC10;alcCreateContext(JLjava/nio/IntBuffer;)J",
                    remap = false
            )
    )
    private void usp$requestFourAuxSends(Args args) {
        IntBuffer orig = args.get(1);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (orig == null) {
                IntBuffer buf = stack.mallocInt(3);
                buf.put(EXTEfx.ALC_MAX_AUXILIARY_SENDS).put(4).put(0).flip();
                args.set(1, buf);
                return;
            }
            int[] original = usp$toArray(orig.duplicate());
            int len = original.length;
            int copyLen = (len > 0 && original[len - 1] == 0) ? len - 1 : len;
            IntBuffer buffer = stack.mallocInt(copyLen + 3);
            if (copyLen > 0) {
                buffer.put(original, 0, copyLen);
            }
            buffer.put(EXTEfx.ALC_MAX_AUXILIARY_SENDS).put(4).put(0);
            args.set(1, buffer.flip());
        }
    }

    @Unique
    private static int[] usp$toArray(IntBuffer buffer) {
        if (buffer.hasArray()) {
            if (buffer.arrayOffset() == 0 && buffer.position() == 0 && buffer.limit() == buffer.array().length) {
                return buffer.array();
            }
            return Arrays.copyOfRange(
                    buffer.array(),
                    buffer.arrayOffset() + buffer.position(),
                    buffer.arrayOffset() + buffer.limit()
            );
        }
        buffer.rewind();
        int[] arr = new int[buffer.remaining()];
        buffer.get(arr);
        return arr;
    }
}
