package com.redsmods.sound_physics_perfected.acoustic.core;

import com.redsmods.sound_physics_perfected.acoustic.nativebridge.NativeAcousticEngine;
import com.redsmods.sound_physics_perfected.acoustic.nativebridge.NativeLoader;

import java.nio.ByteBuffer;
import java.util.function.Consumer;

/**
 * Selects and instantiates the active AcousticEngine backend according to user configuration:
 *   AUTO        - Rust native + JNI if available, seamless fallback to JavaAcousticEngine otherwise
 *   NATIVE_ONLY - Requires Rust native library (throws if unavailable)
 *   JAVA_ONLY   - Forces pure-Java zero-allocation fallback
 */
public final class AcousticEngineFactory {
    public enum BackendMode {
        AUTO,
        NATIVE_ONLY,
        JAVA_ONLY
    }

    private AcousticEngineFactory() {}

    public static AcousticEngine create(BackendMode mode, int gridRadiusSections,
                                        ByteBuffer materialLutBuf, Consumer<String> logger) {
        BackendMode effective = mode != null ? mode : BackendMode.AUTO;
        if (effective == BackendMode.JAVA_ONLY) {
            log(logger, "Acoustic engine mode is JAVA_ONLY: using Pure-Java zero-allocation backend.");
            return new JavaAcousticEngine(materialLutBuf);
        }

        try {
            if (NativeLoader.ensureLoaded()) {
                NativeAcousticEngine engine = new NativeAcousticEngine(gridRadiusSections, materialLutBuf);
                log(logger, "Loaded Rust native acoustic backend: " + engine.getBackendName()
                        + " (" + NativeLoader.getPlatformId() + ").");
                return engine;
            }
            String reason = NativeLoader.getFailureReason();
            if (effective == BackendMode.NATIVE_ONLY) {
                throw new UnsatisfiedLinkError("Backend mode is NATIVE_ONLY but native core could not load: " + reason);
            }
            log(logger, "Rust native acoustic backend unavailable (" + reason
                    + "). Falling back seamlessly to Pure-Java zero-allocation engine.");
            return new JavaAcousticEngine(materialLutBuf);
        } catch (Throwable t) {
            if (effective == BackendMode.NATIVE_ONLY) {
                if (t instanceof RuntimeException re) throw re;
                if (t instanceof Error err) throw err;
                throw new RuntimeException(t);
            }
            log(logger, "Failed initializing Rust native acoustic backend (" + t.getMessage()
                    + "). Falling back seamlessly to Pure-Java zero-allocation engine.");
            return new JavaAcousticEngine(materialLutBuf);
        }
    }

    private static void log(Consumer<String> logger, String msg) {
        if (logger != null) {
            logger.accept(msg);
        }
    }
}
