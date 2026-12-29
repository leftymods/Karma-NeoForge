package net.neoforged.neoforge.internal;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Stores Karma experimental/beta settings (hot-swap mod manager toggle and beta notice dismissal).
 * - Client: <gameDir>/config/karma-experimental.properties
 * - Server: <serverDir>/karma-experimental.properties (right next to eula.txt and server.properties)
 */
public final class KarmaBetaConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger(KarmaBetaConfig.class);
    public static final String FILE_NAME = "karma-experimental.properties";
    private static final String KEY_BETA = "betaFeaturesEnabled";
    private static final String KEY_HIDE_NOTICE = "hideBetaNotice";
    private static final String KEY_CUSTOM_JAVA = "customJavaEnabled";
    private static final String KEY_VULKAN = "vulkanEnabled";
    private static final String KEY_FERRITE = "ferriteModeEnabled";

    private static volatile boolean betaEnabled = false;
    private static volatile boolean hideNotice = false;
    private static volatile boolean customJavaEnabled = false;
    private static volatile boolean vulkanEnabled = false;
    private static volatile boolean ferriteModeEnabled = false;
    private static volatile Path activeFile;

    private KarmaBetaConfig() {}

    public static void loadClient(Path gameDir) {
        if (gameDir == null) return;
        load(gameDir.resolve("config").resolve(FILE_NAME), false);
    }

    public static void loadServer(Path serverDir) {
        if (serverDir == null) return;
        load(serverDir.resolve(FILE_NAME), true);
    }

    private static synchronized void load(Path file, boolean isServer) {
        activeFile = file;
        Properties props = new Properties();
        if (Files.isRegularFile(file)) {
            try (InputStream in = Files.newInputStream(file)) {
                props.load(in);
            } catch (IOException e) {
                LOGGER.warn("Failed to read {}: {}", file, e.getMessage());
            }
            betaEnabled = Boolean.parseBoolean(props.getProperty(KEY_BETA, "false"));
            hideNotice = Boolean.parseBoolean(props.getProperty(KEY_HIDE_NOTICE, "false"));
            customJavaEnabled = Boolean.parseBoolean(props.getProperty(KEY_CUSTOM_JAVA, "false"));
            vulkanEnabled = Boolean.parseBoolean(props.getProperty(KEY_VULKAN, "false"));
            ferriteModeEnabled = Boolean.parseBoolean(props.getProperty(KEY_FERRITE, "false"));
        } else {
            betaEnabled = false;
            hideNotice = false;
            customJavaEnabled = false;
            vulkanEnabled = false;
            ferriteModeEnabled = false;
            save(file, isServer);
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
            save(activeFile, activeFile.getParent() != null && !"config".equals(activeFile.getParent().getFileName().toString()));
        }
    }

    private static void save(Path file, boolean isServer) {
        try {
            if (file.getParent() != null) Files.createDirectories(file.getParent());
            Properties props = new Properties();
            props.setProperty(KEY_BETA, Boolean.toString(betaEnabled));
            props.setProperty(KEY_CUSTOM_JAVA, Boolean.toString(customJavaEnabled));
            if (!isServer) {
                props.setProperty(KEY_VULKAN, Boolean.toString(vulkanEnabled));
                props.setProperty(KEY_FERRITE, Boolean.toString(ferriteModeEnabled));
                props.setProperty(KEY_HIDE_NOTICE, Boolean.toString(hideNotice));
            }
            String comment = isServer
                    ? "Karma NeoForge experimental settings (hot-swap mod manager). Restart required after changes."
                    : "Karma NeoForge client experimental settings. Restart required after toggling betaFeaturesEnabled.";
            try (OutputStream out = Files.newOutputStream(file)) {
                props.store(out, comment);
            }
        } catch (IOException e) {
            LOGGER.warn("Failed to write {}: {}", file, e.getMessage());
        }
    }
}
