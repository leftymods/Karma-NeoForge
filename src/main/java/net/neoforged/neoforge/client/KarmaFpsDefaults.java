package net.neoforged.neoforge.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Applies safe, one-time FPS defaults to a client instance guarded by {@code .karma-fps-v1}.
 * Does not overwrite user settings on subsequent launches and only raises worker thread counts
 * up to half the logical CPU count (clamped to [4, 8]).
 */
public final class KarmaFpsDefaults {
    private static final Logger LOGGER = LoggerFactory.getLogger(KarmaFpsDefaults.class);
    private static final AtomicBoolean APPLIED = new AtomicBoolean(false);
    private static final String MARKER = ".karma-fps-v1";
    private static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private static final Pattern GL_DEBUG_PATTERN = Pattern.compile("(?m)^glDebugVerbosity:[1-9][0-9]*$");
    private static final Pattern FLYWHEEL_WORKERS_PATTERN = Pattern.compile("(?m)^(workerThreads\\s*=\\s*)([0-9]+)\\s*$");

    private KarmaFpsDefaults() {}

    public static void applyOnce(Path gameDir) {
        if (gameDir == null || !APPLIED.compareAndSet(false, true)) {
            return;
        }
        Path marker = gameDir.resolve(MARKER);
        if (Files.exists(marker)) {
            return;
        }

        int targetWorkers = Math.max(4, Math.min(8, Runtime.getRuntime().availableProcessors() / 2));
        boolean changed = false;
        try {
            changed |= disableGlDebugVerbosity(gameDir.resolve("options.txt"));
            changed |= tuneSodiumOptions(gameDir.resolve("config/sodium-options.json"), targetWorkers);
            changed |= tuneFlywheelWorkers(gameDir.resolve("config/flywheel-client.toml"), targetWorkers);
            inspectImmediatelyFast(gameDir.resolve("config/immediatelyfast.json"));
            inspectModernFix(gameDir.resolve("config/modernfix-mixins.properties"));

            Files.createDirectories(gameDir);
            Files.writeString(marker, "applied\n", StandardCharsets.UTF_8);
            if (changed) {
                LOGGER.info("Applied one-time Karma FPS defaults (targetWorkers={}) in {}", targetWorkers, gameDir);
            } else {
                LOGGER.info("Karma FPS defaults marker written (no changes needed) in {}", gameDir);
            }
        } catch (IOException e) {
            LOGGER.warn("Could not apply Karma FPS defaults: {}", e.getMessage());
        }
    }

    private static boolean disableGlDebugVerbosity(Path optionsFile) throws IOException {
        if (!Files.isRegularFile(optionsFile)) {
            return false;
        }
        String text = Files.readString(optionsFile, StandardCharsets.UTF_8);
        String updated = GL_DEBUG_PATTERN.matcher(text).replaceAll("glDebugVerbosity:0");
        if (!updated.equals(text)) {
            Files.writeString(optionsFile, updated, StandardCharsets.UTF_8);
            LOGGER.info("Set glDebugVerbosity:0 in options.txt to reduce OpenGL/Zink overhead");
            return true;
        }
        return false;
    }

    private static boolean tuneSodiumOptions(Path sodiumFile, int targetWorkers) throws IOException {
        if (!Files.isRegularFile(sodiumFile)) {
            return false;
        }
        String text = Files.readString(sodiumFile, StandardCharsets.UTF_8);
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(text);
        } catch (Exception e) {
            LOGGER.warn("Skipping invalid JSON in {}: {}", sodiumFile, e.getMessage());
            return false;
        }
        if (!parsed.isJsonObject()) {
            return false;
        }
        JsonObject root = parsed.getAsJsonObject();
        JsonObject perf = root.has("performance") && root.get("performance").isJsonObject()
                ? root.getAsJsonObject("performance")
                : null;
        if (perf == null || !perf.has("chunk_builder_threads") || !perf.get("chunk_builder_threads").isJsonPrimitive()) {
            return false;
        }
        int current;
        try {
            current = perf.get("chunk_builder_threads").getAsInt();
        } catch (Exception e) {
            return false;
        }
        // Respect explicit 0 (auto/disabled) and user values already >= targetWorkers.
        if (current <= 0 || current >= targetWorkers) {
            return false;
        }
        perf.addProperty("chunk_builder_threads", targetWorkers);
        Files.writeString(sodiumFile, PRETTY_GSON.toJson(root) + "\n", StandardCharsets.UTF_8);
        LOGGER.info("Raised Sodium chunk_builder_threads from {} to {}", current, targetWorkers);
        return true;
    }

    private static boolean tuneFlywheelWorkers(Path flywheelFile, int targetWorkers) throws IOException {
        if (!Files.isRegularFile(flywheelFile)) {
            return false;
        }
        String text = Files.readString(flywheelFile, StandardCharsets.UTF_8);
        Matcher matcher = FLYWHEEL_WORKERS_PATTERN.matcher(text);
        if (!matcher.find()) {
            return false;
        }
        int current;
        try {
            current = Integer.parseInt(matcher.group(2));
        } catch (NumberFormatException e) {
            return false;
        }
        // Respect explicit 0 (disabled) and user values already >= targetWorkers (-1 is unmatched by regex).
        if (current <= 0 || current >= targetWorkers) {
            return false;
        }
        String updated = matcher.replaceFirst(Matcher.quoteReplacement(matcher.group(1) + targetWorkers));
        if (!updated.equals(text)) {
            Files.writeString(flywheelFile, updated, StandardCharsets.UTF_8);
            LOGGER.info("Raised Flywheel workerThreads from {} to {}", current, targetWorkers);
            return true;
        }
        return false;
    }

    private static void inspectImmediatelyFast(Path configFile) {
        if (!Files.isRegularFile(configFile)) {
            return;
        }
        // Intentionally do not force experimental_screen_batching=true: ImmediatelyFast marks it experimental
        // and modded packs with Iris + custom GUI mods (e.g. spatial-gui, custom resource packs) can hit glitches.
        LOGGER.debug("Checked {}; leaving experimental_screen_batching at user setting", configFile.getFileName());
    }

    private static void inspectModernFix(Path configFile) {
        if (!Files.isRegularFile(configFile)) {
            return;
        }
        // Safe ModernFix perf mixins are enabled by default; preserve explicit user overrides untouched.
        LOGGER.debug("Checked {}; preserving existing ModernFix mixin overrides", configFile.getFileName());
    }
}
