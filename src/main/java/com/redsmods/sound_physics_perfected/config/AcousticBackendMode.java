package com.redsmods.sound_physics_perfected.config;

import com.redsmods.sound_physics_perfected.acoustic.core.AcousticEngineFactory;

public enum AcousticBackendMode {
    AUTO,
    NATIVE_ONLY,
    JAVA_ONLY;

    public AcousticEngineFactory.BackendMode toFactoryMode() {
        return switch (this) {
            case AUTO -> AcousticEngineFactory.BackendMode.AUTO;
            case NATIVE_ONLY -> AcousticEngineFactory.BackendMode.NATIVE_ONLY;
            case JAVA_ONLY -> AcousticEngineFactory.BackendMode.JAVA_ONLY;
        };
    }
}
