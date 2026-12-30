package net.neoforged.neoforge.internal;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * OpenGL -> Vulkan bridge powered by Mesa3D Zink on Windows.
 * All Minecraft 1.21.1 mods keep calling standard OpenGL/LWJGL APIs while Zink
 * translates them to Vulkan 1.x/1.4 transparently. Enabled by default on Windows
 * when Vulkan and the Zink runtime are available; controlled by vulkanEnabled in
 * config/karma-experimental.properties.
 */
public final class KarmaVulkanBackend {
    private static final Logger LOGGER = LoggerFactory.getLogger(KarmaVulkanBackend.class);
    public static final String ZINK_DIR_NAME = "karma-vulkan";
    private static volatile boolean configured = false;
    private static volatile boolean zinkActive = false;
    private static volatile Path activeGameDir;

    private KarmaVulkanBackend() {}

    public static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    public static boolean isSystemVulkanAvailable() {
        if (!isWindows()) return false;
        String winDir = System.getenv("SystemRoot");
        if (winDir == null || winDir.isBlank()) winDir = "C:\\Windows";
        return Files.isRegularFile(Path.of(winDir, "System32", "vulkan-1.dll"));
    }

    public static Path zinkDir(Path gameDir) {
        return gameDir.resolve(ZINK_DIR_NAME);
    }

    public static boolean isZinkRuntimeInstalled(Path gameDir) {
        Path dir = zinkDir(gameDir);
        return Files.isRegularFile(dir.resolve("opengl32.dll"))
                && Files.isRegularFile(dir.resolve("libgallium_wgl.dll"));
    }

    /**
     * Call BEFORE GLFW/OpenGL initializes (from early startup or launcher args).
     * Never throws; falls back cleanly to native OpenGL if Vulkan or Zink is unavailable.
     */
    public static synchronized boolean configureBeforeGl(Path gameDir) {
        if (configured) return zinkActive;
        configured = true;
        activeGameDir = gameDir;
        KarmaBetaConfig.loadClientIfNeeded(gameDir);
        if (!KarmaBetaConfig.isVulkanEnabled()) {
            return false;
        }
        if (!isWindows()) {
            LOGGER.info("KarmaVulkanBackend: non-Windows OS, keeping native OpenGL");
            return false;
        }
        if (!isSystemVulkanAvailable()) {
            LOGGER.warn("KarmaVulkanBackend: vulkan-1.dll not found, falling back to OpenGL");
            return false;
        }
        // Initialize Rust helper; Zink env defaults are set in JNI_OnLoad before libgallium_wgl.dll loads.
        // Leave ZINK_DESCRIPTORS unset so Mesa 26.x selects the optimal descriptor mode for BAR/VRAM size.
        KarmaRustRuntime.initialize(gameDir);
        boolean preloaded = Boolean.getBoolean("karma.vulkan.zink.preloaded");
        if (!preloaded) {
            KarmaRustRuntime.setEnvIfLoaded("GALLIUM_DRIVER", "zink");
            KarmaRustRuntime.setEnvIfLoaded("ZINK_HANG_ABORT", "0");
        }
        if (!preloaded && !isZinkRuntimeInstalled(gameDir)) {
            LOGGER.warn("KarmaVulkanBackend: Zink runtime not found in {}, falling back to OpenGL", zinkDir(gameDir));
            return false;
        }
        String customLib = System.getProperty("org.lwjgl.opengl.libname");
        Path opengl32 = null;
        if (customLib != null && !customLib.isBlank()) {
            opengl32 = Path.of(customLib).toAbsolutePath().normalize();
        } else if (isZinkRuntimeInstalled(gameDir)) {
            opengl32 = zinkDir(gameDir).resolve("opengl32.dll").toAbsolutePath().normalize();
            // Tell LWJGL to bind Mesa3D's opengl32.dll instead of System32's native OpenGL driver.
            System.setProperty("org.lwjgl.opengl.libname", opengl32.toString());
        } else if (!preloaded) {
            return false;
        }
        System.setProperty("karma.vulkan.zink", "true");
        try {
            Path lock = zinkDir(gameDir).resolve("launch.lock");
            if (Files.isRegularFile(lock)) {
                LOGGER.warn("KarmaVulkanBackend: previous Zink launch did not finish cleanly (launch.lock present).");
            }
            Files.createDirectories(lock.getParent());
            Files.writeString(lock, Long.toString(System.currentTimeMillis()));
        } catch (Exception ignored) {}
        LOGGER.info("KarmaVulkanBackend: configured OpenGL->Vulkan (Zink) via {} (preloaded={})",
                opengl32 != null ? opengl32 : "<preloaded>", preloaded);
        return true;
    }

    /** Called after GL capabilities are created to confirm the actual renderer string. */
    public static void reportGlRenderer(String glRenderer) {
        if (glRenderer == null || glRenderer.isBlank()) return;
        Path dir = activeGameDir != null ? activeGameDir : Path.of("").toAbsolutePath().normalize();
        try {
            Files.deleteIfExists(zinkDir(dir).resolve("launch.lock"));
        } catch (Exception ignored) {}
        String lower = glRenderer.toLowerCase(Locale.ROOT);
        if (lower.contains("zink")) {
            zinkActive = true;
            LOGGER.info("KarmaVulkanBackend: ACTIVE OpenGL-on-Vulkan renderer: {}", glRenderer);
        } else {
            zinkActive = false;
            LOGGER.info("KarmaVulkanBackend: running native OpenGL renderer: {}", glRenderer);
        }
    }

    public static boolean isZinkActive() {
        return zinkActive;
    }

    public static String activeStatusLabel() {
        if (zinkActive) return "§aVulkan (Zink)";
        if (KarmaBetaConfig.isVulkanEnabled()) return "§eOpenGL (Zink не загружен)";
        return "§fOpenGL";
    }
}
