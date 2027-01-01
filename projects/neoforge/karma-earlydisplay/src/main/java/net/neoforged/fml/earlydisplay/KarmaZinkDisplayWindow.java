package net.neoforged.fml.earlydisplay;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.Properties;

/**
 * Thin ImmediateWindowProvider wrapper that preloads Mesa3D Zink's opengl32.dll
 * BEFORE GLFW initializes (when vulkanEnabled=true in config/karma-experimental.properties).
 * Eliminates the need for any -javaagent JVM flag in Prism, Halky, TLauncher or dev runs.
 */
public final class KarmaZinkDisplayWindow extends DisplayWindow {
    static {
        preloadZinkIfEnabled();
    }

    public KarmaZinkDisplayWindow() {
        super();
    }

    @Override
    public Runnable initialize(String[] arguments) {
        try {
            KarmaProceduralFox.logStartupBannerOnce(arguments);
        } catch (Throwable ignored) {}
        return super.initialize(arguments);
    }

    private static void preloadZinkIfEnabled() {
        try {
            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            if (!os.contains("win")) return;

            // Skip if already preloaded by launcher/agent.
            if (Boolean.getBoolean("karma.vulkan.zink.preloaded")) return;

            Path gameDir = Path.of("").toAbsolutePath().normalize();
            String customLib = System.getProperty("org.lwjgl.opengl.libname");

            boolean wantZink;
            Path cfg = gameDir.resolve("config").resolve("karma-experimental.properties");
            Properties props = new Properties();
            if (Files.isRegularFile(cfg)) {
                try (InputStream in = Files.newInputStream(cfg)) {
                    props.load(in);
                }
            }
            String explicit = System.getProperty("karma.vulkan.zink");
            if (explicit != null && !explicit.isBlank()) {
                wantZink = Boolean.parseBoolean(explicit);
            } else {
                wantZink = Boolean.parseBoolean(props.getProperty("vulkanEnabled", "true"));
            }
            if (!wantZink) return;

            String winDir = System.getenv("SystemRoot");
            if (winDir == null || winDir.isBlank()) winDir = "C:\\Windows";
            if (!Files.isRegularFile(Path.of(winDir, "System32", "vulkan-1.dll"))) {
                System.out.println("[KarmaZinkDisplayWindow] vulkan-1.dll not found, keeping native OpenGL");
                return;
            }

            Path opengl32 = (customLib != null && !customLib.isBlank())
                    ? Path.of(customLib).toAbsolutePath().normalize()
                    : gameDir.resolve("karma-vulkan").resolve("opengl32.dll").toAbsolutePath().normalize();
            Path gallium = opengl32.getParent().resolve("libgallium_wgl.dll");
            if (!Files.isRegularFile(opengl32) || !Files.isRegularFile(gallium)) {
                System.out.println("[KarmaZinkDisplayWindow] Zink runtime not found in " + opengl32.getParent()
                        + ", falling back to OpenGL");
                return;
            }

            // Trigger JNI_OnLoad in karma_rt_rust.dll to set Mesa3D Zink env defaults
            // (GALLIUM_DRIVER=zink, ZINK_HANG_ABORT=0)
            // before libgallium_wgl.dll is loaded. Uses a separate filename so KarmaRustRuntime can
            // load karma_rt_rust.dll later from its own classloader without conflict.
            // Always set Mesa3D Zink env defaults before libgallium_wgl.dll is loaded
            // (independent of customJavaEnabled, which controls Rust compute accelerators).
            preloadEnvDefaults(gameDir);

            System.setProperty("org.lwjgl.opengl.libname", opengl32.toString());
            System.setProperty("karma.vulkan.zink", "true");
            // Preload dependency first so Windows loader finds it even if karma-vulkan isn't on PATH.
            System.load(gallium.toString());
            System.load(opengl32.toString());
            System.setProperty("karma.vulkan.zink.preloaded", "true");
            System.out.println("[KarmaZinkDisplayWindow] Preloaded Mesa3D Zink: " + opengl32);
        } catch (Throwable t) {
            System.err.println("[KarmaZinkDisplayWindow] Zink preload skipped (falling back to OpenGL): " + t);
        }
    }

    private static void preloadEnvDefaults(Path gameDir) {
        if (Boolean.getBoolean("karma.zink.env.loaded")) return;
        try (InputStream in = KarmaZinkDisplayWindow.class.getResourceAsStream("/native/karma_rt_rust.dll")) {
            if (in == null) return;
            Path nativeDir = gameDir.resolve("karma-native");
            Files.createDirectories(nativeDir);
            Path envDll = nativeDir.resolve("karma_zink_env.dll");
            Path tmp = Files.createTempFile(nativeDir, "karma-zink-env-", ".tmp");
            try {
                Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
                boolean needsReplace = !Files.isRegularFile(envDll) || !sha256Equal(envDll, tmp);
                if (needsReplace) {
                    try {
                        Files.move(tmp, envDll, StandardCopyOption.REPLACE_EXISTING);
                    } catch (java.nio.file.AccessDeniedException moveEx) {
                        // If the DLL is already loaded/locked, reuse the existing file.
                        if (!Files.isRegularFile(envDll)) throw moveEx;
                    }
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
            System.load(envDll.toAbsolutePath().toString());
            System.setProperty("karma.zink.env.loaded", "true");
        } catch (Throwable t) {
            System.out.println("[KarmaZinkDisplayWindow] Zink env helper skipped: " + t);
        }
    }

    private static boolean sha256Equal(Path a, Path b) {
        try {
            if (Files.size(a) != Files.size(b)) return false;
            java.security.MessageDigest mdA = java.security.MessageDigest.getInstance("SHA-256");
            java.security.MessageDigest mdB = java.security.MessageDigest.getInstance("SHA-256");
            mdA.update(Files.readAllBytes(a));
            mdB.update(Files.readAllBytes(b));
            return java.util.Arrays.equals(mdA.digest(), mdB.digest());
        } catch (Exception e) {
            return false;
        }
    }
}
