package net.neoforged.neoforge.client;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Applies safe, one-time Karma performance defaults to a client instance.
 * Never overwrites choices a player makes afterwards (guarded by a marker file).
 */
public final class KarmaClientDefaults {
    private static final Logger LOGGER = LoggerFactory.getLogger(KarmaClientDefaults.class);
    private static final AtomicBoolean APPLIED = new AtomicBoolean(false);
    private static final String MARKER = ".karma-perf-defaults-v1";

    private KarmaClientDefaults() {}

    public static void applyOnce(Path gameDir) {
        if (gameDir == null || !APPLIED.compareAndSet(false, true)) {
            return;
        }
        try {
            Path marker = gameDir.resolve(MARKER);
            if (Files.exists(marker)) {
                return;
            }
            replaceOnce(gameDir.resolve("options.txt"), "syncChunkWrites:true", "syncChunkWrites:false");
            replaceOnce(gameDir.resolve("options.txt"), "menuBackgroundBlurriness:5", "menuBackgroundBlurriness:0");
            replaceOnce(gameDir.resolve("config/fml.toml"), "disableConfigWatcher = false", "disableConfigWatcher = true");
            replaceOnce(gameDir.resolve("config/jei/client/jei-client.ini"), "tooltipSearchMode = ENABLED", "tooltipSearchMode = REQUIRE_PREFIX");
            replaceOnce(gameDir.resolve("config/watut-client.toml"), "dontSendDetailedGUIInfo = false", "dontSendDetailedGUIInfo = true");
            replaceOnce(gameDir.resolve("config/emi.css"), "index-source: creative;", "index-source: registered;");
            Files.createDirectories(gameDir);
            Files.writeString(marker, "applied\n", StandardCharsets.UTF_8);
            LOGGER.info("Applied one-time Karma performance defaults in {}", gameDir);
        } catch (IOException e) {
            LOGGER.warn("Could not apply Karma performance defaults: {}", e.getMessage());
        }
    }

    private static void replaceOnce(Path file, String from, String to) throws IOException {
        if (!Files.isRegularFile(file)) {
            return;
        }
        String text = Files.readString(file, StandardCharsets.UTF_8);
        if (text.contains(from)) {
            Files.writeString(file, text.replace(from, to), StandardCharsets.UTF_8);
            LOGGER.info("Karma default updated in {}: {} -> {}", file.getFileName(), from, to);
        }
    }
}
