package com.redsmods.sound_physics_perfected.acoustic.nativebridge;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Extracts and loads the platform-specific Rust native library (`spp_native`) from JAR resources
 * (`/natives/<os>-<arch>/...`) into a SHA-256 verified temporary cache directory.
 * On any error or unsupported platform, logs one clear message and returns false for seamless Java fallback.
 */
public final class NativeLoader {
    private static final AtomicBoolean ATTEMPTED = new AtomicBoolean(false);
    private static volatile boolean loaded = false;
    private static volatile String failureReason = null;
    private static volatile String platformId = detectPlatformId();

    private NativeLoader() {}

    public static boolean isLoaded() {
        return loaded;
    }

    public static String getFailureReason() {
        return failureReason;
    }

    public static String getPlatformId() {
        return platformId;
    }

    public static synchronized boolean ensureLoaded() {
        if (loaded) return true;
        if (ATTEMPTED.get()) return false;
        ATTEMPTED.set(true);

        // 1. Optional explicit path override (dev / test / JMH)
        String explicitPath = System.getProperty("spp.native.path");
        if (explicitPath != null && !explicitPath.isBlank()) {
            try {
                Path p = Path.of(explicitPath).toAbsolutePath();
                if (Files.isRegularFile(p)) {
                    System.load(p.toString());
                    loaded = true;
                    return true;
                }
                failureReason = "Configured -Dspp.native.path does not exist: " + p;
            } catch (Throwable t) {
                failureReason = "Failed loading -Dspp.native.path (" + explicitPath + "): " + t.getMessage();
            }
            return false;
        }

        // 2. Detect platform and extract from /natives/<os>-<arch>/<libName>
        String plat = platformId;
        if (plat == null) {
            failureReason = "Unsupported OS/architecture: "
                    + System.getProperty("os.name") + " / " + System.getProperty("os.arch");
            return false;
        }

        String libFile = libraryFileName(plat);
        String resourcePath = "/natives/" + plat + "/" + libFile;

        byte[] payload;
        try (InputStream is = NativeLoader.class.getResourceAsStream(resourcePath)) {
            if (is == null) {
                failureReason = "Native library resource not bundled for platform " + plat + " (" + resourcePath + ")";
                return false;
            }
            payload = is.readAllBytes();
        } catch (IOException e) {
            failureReason = "Failed reading native resource " + resourcePath + ": " + e.getMessage();
            return false;
        }

        try {
            String sha256 = sha256Hex(payload);
            Path cacheDir = Path.of(System.getProperty("java.io.tmpdir"), "spp-native-cache", plat + "-" + sha256.substring(0, 16));
            Files.createDirectories(cacheDir);
            Path targetFile = cacheDir.resolve(libFile);

            boolean validExisting = false;
            if (Files.isRegularFile(targetFile) && Files.size(targetFile) == payload.length) {
                String existingHash = sha256Hex(Files.readAllBytes(targetFile));
                validExisting = sha256.equals(existingHash);
            }
            if (!validExisting) {
                Path tmpFile = Files.createTempFile(cacheDir, "spp_native_", ".tmp");
                try {
                    Files.write(tmpFile, payload);
                    Files.move(tmpFile, targetFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException atomicEx) {
                    Files.move(tmpFile, targetFile, StandardCopyOption.REPLACE_EXISTING);
                } finally {
                    Files.deleteIfExists(tmpFile);
                }
            }

            System.load(targetFile.toAbsolutePath().toString());
            loaded = true;
            return true;
        } catch (Throwable t) {
            failureReason = "Unable to load Rust native acoustic core (" + plat + "): " + t.getClass().getSimpleName() + ": " + t.getMessage();
            return false;
        }
    }

    public static String detectPlatformId() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);

        String normOs;
        if (os.contains("win")) {
            normOs = "windows";
        } else if (os.contains("mac") || os.contains("darwin")) {
            normOs = "macos";
        } else if (os.contains("linux")) {
            normOs = "linux";
        } else {
            return null;
        }

        String normArch;
        if (arch.equals("amd64") || arch.equals("x86_64") || arch.equals("x64")) {
            normArch = "x86_64";
        } else if (arch.equals("aarch64") || arch.equals("arm64")) {
            normArch = "aarch64";
        } else {
            return null;
        }

        // Supported target matrix: windows-x86_64, linux-x86_64, linux-aarch64, macos-aarch64, macos-x86_64
        if (normOs.equals("windows") && !normArch.equals("x86_64")) {
            return null;
        }
        return normOs + "-" + normArch;
    }

    public static String libraryFileName(String platform) {
        if (platform.startsWith("windows-")) {
            return "spp_native.dll";
        } else if (platform.startsWith("macos-")) {
            return "libspp_native.dylib";
        } else {
            return "libspp_native.so";
        }
    }

    private static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(data);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
