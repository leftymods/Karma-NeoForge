package net.neoforged.neoforge.internal;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Stores Karma experimental/beta settings (hot-swap mod manager toggle, Vulkan/Zink,
 * Rust runtime and Ferrite-mode memory optimizer).
 * - Client: <gameDir>/config/karma-experimental.properties
 * - Server: <serverDir>/karma-experimental.properties (right next to eula.txt and server.properties)
 */
public final class KarmaBetaConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger(KarmaBetaConfig.class);
    public static final String FILE_NAME = "karma-experimental.properties";
    private static final String DEFAULT_MARKER = ".karma-defaults-v5";
    private static final String KEY_BETA = "betaFeaturesEnabled";
    private static final String KEY_HIDE_NOTICE = "hideBetaNotice";
    private static final String KEY_CUSTOM_JAVA = "customJavaEnabled";
    private static final String KEY_VULKAN = "vulkanEnabled";
    private static final String KEY_FERRITE = "ferriteModeEnabled";

    private static volatile boolean loaded = false;
    private static volatile boolean activeIsServer = false;
    private static volatile boolean betaEnabled = false;
    private static volatile boolean hideNotice = false;
    private static volatile boolean customJavaEnabled = true;
    private static volatile boolean vulkanEnabled = false;
    private static volatile boolean ferriteModeEnabled = true;
    private static volatile Path activeFile;

    private KarmaBetaConfig() {}

    public static void loadClient(Path gameDir) {
        if (gameDir == null) return;
        load(gameDir.resolve("config").resolve(FILE_NAME), false);
    }

    public static void loadClientIfNeeded(Path gameDir) {
        if (!loaded && gameDir != null) {
            loadClient(gameDir);
        }
    }

    public static void loadServer(Path serverDir) {
        if (serverDir == null) return;
        load(serverDir.resolve(FILE_NAME), true);
    }

    private static synchronized void load(Path file, boolean isServer) {
        if (loaded && file.equals(activeFile) && activeIsServer == isServer) {
            return;
        }
        Path marker = file.getParent() != null ? file.getParent().resolve(DEFAULT_MARKER) : null;
        boolean migrated = false;
        boolean savedOk = true;
        if (Files.isRegularFile(file)) {
            Properties props = new Properties();
            try (InputStream in = Files.newInputStream(file)) {
                props.load(in);
            } catch (IOException e) {
                LOGGER.warn("Failed to read {}: {}", file, e.getMessage());
                return;
            }
            activeFile = file;
            activeIsServer = isServer;
            betaEnabled = Boolean.parseBoolean(props.getProperty(KEY_BETA, "false"));
            hideNotice = Boolean.parseBoolean(props.getProperty(KEY_HIDE_NOTICE, "false"));
            customJavaEnabled = Boolean.parseBoolean(props.getProperty(KEY_CUSTOM_JAVA, "true"));
            vulkanEnabled = Boolean.parseBoolean(props.getProperty(KEY_VULKAN, "false"));
            ferriteModeEnabled = Boolean.parseBoolean(props.getProperty(KEY_FERRITE, "true"));
            if (marker == null || !Files.exists(marker)) {
                // One-time migration (v5): disable hot-swap (betaFeaturesEnabled) and Vulkan/Zink by default,
                // while keeping customJavaEnabled and ferriteModeEnabled enabled by default.
                betaEnabled = false;
                customJavaEnabled = true;
                ferriteModeEnabled = true;
                if (!isServer) {
                    vulkanEnabled = false;
                }
                migrated = true;
                savedOk = save(file, isServer);
            }
        } else {
            activeFile = file;
            activeIsServer = isServer;
            betaEnabled = false;
            hideNotice = false;
            customJavaEnabled = true;
            vulkanEnabled = false;
            ferriteModeEnabled = true;
            savedOk = save(file, isServer);
        }
        loaded = true;
        if (savedOk && marker != null && !Files.exists(marker)) {
            try {
                Files.createDirectories(marker.getParent());
                Files.writeString(marker, "v5\n", StandardCharsets.UTF_8);
            } catch (IOException e) {
                LOGGER.warn("Failed to write {}: {}", marker, e.getMessage());
            }
        }
        if (migrated) {
            LOGGER.info("Migrated {} to defaults v5 (betaFeaturesEnabled=false, vulkanEnabled=false, customJavaEnabled=true, ferriteModeEnabled=true)", file.getFileName());
        }
        LOGGER.info("Loaded {} (betaFeaturesEnabled={}, hideBetaNotice={}, customJavaEnabled={}, vulkanEnabled={}, ferriteModeEnabled={})",
                file.getFileName(), betaEnabled, hideNotice, customJavaEnabled, vulkanEnabled, ferriteModeEnabled);
    }

    public static boolean isBetaEnabled() {
        return betaEnabled;
    }

    public static boolean isNoticeHidden() {
        return hideNotice;
    }

    public static boolean isCustomJavaEnabled() {
        return customJavaEnabled;
    }

    public static boolean isVulkanEnabled() {
        return vulkanEnabled;
    }

    public static boolean isFerriteModeEnabled() {
        return ferriteModeEnabled;
    }

    public static synchronized void setBetaEnabled(boolean enabled) {
        betaEnabled = enabled;
        saveCurrent();
    }

    public static synchronized void setCustomJavaEnabled(boolean enabled) {
        customJavaEnabled = enabled;
        saveCurrent();
    }

    public static synchronized void setVulkanEnabled(boolean enabled) {
        vulkanEnabled = enabled;
        saveCurrent();
    }

    public static synchronized void setFerriteModeEnabled(boolean enabled) {
        ferriteModeEnabled = enabled;
        saveCurrent();
    }

    public static synchronized void setNoticeHidden(boolean hidden) {
        hideNotice = hidden;
        saveCurrent();
    }

    public static synchronized void saveAll(boolean beta, boolean hidden) {
        betaEnabled = beta;
        hideNotice = hidden;
        saveCurrent();
    }

    private static void saveCurrent() {
        if (activeFile != null) {
            save(activeFile, activeIsServer);
        }
    }

    private static boolean save(Path file, boolean isServer) {
        try {
            if (file.getParent() != null) Files.createDirectories(file.getParent());
            Properties props = new Properties();
            props.setProperty(KEY_BETA, Boolean.toString(betaEnabled));
            props.setProperty(KEY_CUSTOM_JAVA, Boolean.toString(customJavaEnabled));
            props.setProperty(KEY_FERRITE, Boolean.toString(ferriteModeEnabled));
            if (!isServer) {
                props.setProperty(KEY_VULKAN, Boolean.toString(vulkanEnabled));
                props.setProperty(KEY_HIDE_NOTICE, Boolean.toString(hideNotice));
            }
            String comment = isServer
                    ? "Karma NeoForge experimental settings (hot-swap mod manager). Restart required after changes."
                    : "Karma NeoForge client experimental settings. Restart required after toggling betaFeaturesEnabled.";
            Path parent = file.getParent();
            Path tmp = Files.createTempFile(parent != null ? parent : Path.of("."), "karma-exp-", ".tmp");
            try {
                try (OutputStream out = Files.newOutputStream(tmp)) {
                    props.store(out, comment);
                }
                try {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException atomicEx) {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
                }
                return true;
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException e) {
            LOGGER.warn("Failed to write {}: {}", file, e.getMessage());
            return false;
        }
    }
}
