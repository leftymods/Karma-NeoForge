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
 * Stores Karma experimental/beta settings (hot-swap mod manager toggle,
 * Rust runtime, and Ferrite-mode memory optimizer).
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
    private static final String KEY_FERRITE = "ferriteModeEnabled";
    private static final String KEY_NVIDIUM = "nvidiumEnabled";
    private static final String KEY_REGION_KEEP = "regionKeepDistance";

    private static volatile boolean loaded = false;
    private static volatile boolean activeIsServer = false;
    private static volatile boolean betaEnabled = false;
    private static volatile boolean hideNotice = false;
    private static volatile boolean customJavaEnabled = true;
    private static volatile boolean ferriteModeEnabled = true;
    private static volatile boolean nvidiumEnabled = false;
    private static volatile int regionKeepDistance = 48;
    private static volatile Path activeFile;
    private static volatile Path failedFile;

    private KarmaBetaConfig() {}

    public static void loadClient(Path gameDir) {
        if (gameDir == null) return;
        load(gameDir.resolve("config").resolve(FILE_NAME), false);
    }

    public static void loadClientIfNeeded(Path gameDir) {
        if (loaded || gameDir == null) return;
        Path file = gameDir.resolve("config").resolve(FILE_NAME);
        if (file.equals(failedFile)) return;
        loadClient(gameDir);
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
                failedFile = file;
                return;
            }
            activeFile = file;
            activeIsServer = isServer;
            betaEnabled = Boolean.parseBoolean(props.getProperty(KEY_BETA, "false"));
            hideNotice = Boolean.parseBoolean(props.getProperty(KEY_HIDE_NOTICE, "false"));
            customJavaEnabled = Boolean.parseBoolean(props.getProperty(KEY_CUSTOM_JAVA, "true"));
            ferriteModeEnabled = Boolean.parseBoolean(props.getProperty(KEY_FERRITE, "true"));
            nvidiumEnabled = Boolean.parseBoolean(props.getProperty(KEY_NVIDIUM, "false"));
            regionKeepDistance = parseKeepDistance(props.getProperty(KEY_REGION_KEEP, "48"));
            if (marker == null || !Files.exists(marker)) {
                betaEnabled = false;
                customJavaEnabled = true;
                ferriteModeEnabled = true;
                migrated = true;
                savedOk = save(file, isServer);
            }
        } else {
            activeFile = file;
            activeIsServer = isServer;
            betaEnabled = false;
            hideNotice = false;
            customJavaEnabled = true;
            ferriteModeEnabled = true;
            nvidiumEnabled = false;
            regionKeepDistance = 48;
            savedOk = save(file, isServer);
        }
        loaded = true;
        if (file.equals(failedFile)) {
            failedFile = null;
        }
        if (savedOk && marker != null && !Files.exists(marker)) {
            try {
                Files.createDirectories(marker.getParent());
                Files.writeString(marker, "v5\n", StandardCharsets.UTF_8);
            } catch (IOException e) {
                LOGGER.warn("Failed to write {}: {}", marker, e.getMessage());
            }
        }
        if (migrated) {
            LOGGER.info("Migrated {} to defaults v5 (betaFeaturesEnabled=false, customJavaEnabled=true, ferriteModeEnabled=true)", file.getFileName());
        }
        LOGGER.info("Loaded {} (betaFeaturesEnabled={}, hideBetaNotice={}, customJavaEnabled={}, ferriteModeEnabled={}, nvidiumEnabled={}, regionKeepDistance={})",
                file.getFileName(), betaEnabled, hideNotice, customJavaEnabled, ferriteModeEnabled, nvidiumEnabled, regionKeepDistance);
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

    public static boolean isFerriteModeEnabled() {
        return ferriteModeEnabled;
    }

    public static boolean isNvidiumEnabled() {
        return nvidiumEnabled;
    }

    public static int getRegionKeepDistance() {
        return regionKeepDistance;
    }

    public static synchronized void setNvidiumEnabled(boolean enabled) {
        nvidiumEnabled = enabled;
        saveCurrent();
    }

    public static synchronized void setRegionKeepDistance(int chunks) {
        regionKeepDistance = Math.max(0, Math.min(128, chunks));
        saveCurrent();
    }

    private static int parseKeepDistance(String raw) {
        try {
            return Math.max(0, Math.min(128, Integer.parseInt(raw.trim())));
        } catch (Exception e) {
            return 48;
        }
    }

    public static synchronized void setBetaEnabled(boolean enabled) {
        betaEnabled = enabled;
        saveCurrent();
    }

    public static synchronized void setCustomJavaEnabled(boolean enabled) {
        customJavaEnabled = enabled;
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
                props.setProperty(KEY_NVIDIUM, Boolean.toString(nvidiumEnabled));
                props.setProperty(KEY_REGION_KEEP, Integer.toString(regionKeepDistance));
                props.setProperty(KEY_HIDE_NOTICE, Boolean.toString(hideNotice));
            }
            String comment = isServer
                    ? "Karma NeoForge experimental settings (hot-swap mod manager). Restart required after changes."
                    : "Karma NeoForge client experimental settings. Restart required after changing betaFeaturesEnabled or customJavaEnabled.";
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
