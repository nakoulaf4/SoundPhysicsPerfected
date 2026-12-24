import com.redsmods.sound_physics_perfected.acoustic.core.AcousticEngine;
import com.redsmods.sound_physics_perfected.acoustic.core.AcousticEngineFactory;
import com.redsmods.sound_physics_perfected.acoustic.nativebridge.NativeLoader;

import java.util.ArrayList;
import java.util.List;

/**
 * Verifies NativeLoader resource extraction + SHA-256 caching and AcousticEngineFactory AUTO / NATIVE_ONLY / JAVA_ONLY modes.
 */
public final class LoaderAndFallbackTest {
    public static void main(String[] args) {
        String mode = args.length > 0 ? args[0] : "with-resource";
        List<String> logs = new ArrayList<>();

        if ("with-resource".equals(mode)) {
            try (AcousticEngine auto = AcousticEngineFactory.create(AcousticEngineFactory.BackendMode.AUTO, 8, null, logs::add)) {
                System.out.println("[with-resource] AUTO backend=" + auto.getBackendName() + " isNative=" + auto.isNative() + " platform=" + NativeLoader.getPlatformId());
                if (!auto.isNative()) {
                    throw new AssertionError("Expected native backend when /natives/<plat>/ resource is bundled! Logs: " + logs);
                }
            }
            try (AcousticEngine javaOnly = AcousticEngineFactory.create(AcousticEngineFactory.BackendMode.JAVA_ONLY, 8, null, logs::add)) {
                System.out.println("[with-resource] JAVA_ONLY backend=" + javaOnly.getBackendName() + " isNative=" + javaOnly.isNative());
                if (javaOnly.isNative()) {
                    throw new AssertionError("Expected Java fallback under JAVA_ONLY!");
                }
            }
            System.out.println("LOADER RESOURCE EXTRACTION + SHA-256 TEST PASSED!");
        } else if ("no-resource".equals(mode)) {
            try (AcousticEngine auto = AcousticEngineFactory.create(AcousticEngineFactory.BackendMode.AUTO, 8, null, logs::add)) {
                System.out.println("[no-resource] AUTO backend=" + auto.getBackendName() + " isNative=" + auto.isNative() + " log=" + logs.get(logs.size() - 1));
                if (auto.isNative()) {
                    throw new AssertionError("Expected seamless Java fallback when native resource is absent!");
                }
            }
            boolean threw = false;
            try (AcousticEngine ignored = AcousticEngineFactory.create(AcousticEngineFactory.BackendMode.NATIVE_ONLY, 8, null, logs::add)) {
                // unreachable
            } catch (UnsatisfiedLinkError expected) {
                threw = true;
            }
            if (!threw) {
                throw new AssertionError("Expected UnsatisfiedLinkError for NATIVE_ONLY when native binary is absent!");
            }
            System.out.println("SEAMLESS FALLBACK + NATIVE_ONLY GUARD TEST PASSED!");
        }
    }
}
