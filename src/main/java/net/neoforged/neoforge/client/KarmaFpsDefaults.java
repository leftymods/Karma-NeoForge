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
 * Applies safe, one-time FPS and anti-freeze defaults to a client instance guarded by {@code .karma-fps-v2}.
 * Does not overwrite user settings on subsequent launches:
 * - Disables {@code glDebugVerbosity} to reduce OpenGL/Zink overhead.
 * - Caps extreme {@code renderDistance} (>16 -> 12) and {@code simulationDistance} (>10 -> 8).
 * - Clamps Sodium and Flywheel worker threads to avoid both under-utilization and hybrid-CPU oversubscription.
 * - Enables safe Sodium culling flags when explicitly disabled.
 */
public final class KarmaFpsDefaults {
    private static final Logger LOGGER = LoggerFactory.getLogger(KarmaFpsDefaults.class);
    private static final AtomicBoolean APPLIED = new AtomicBoolean(false);
    private static final String MARKER = ".karma-fps-v2";
    private static final int MAX_RENDER_DISTANCE = 16;
    private static final int SAFE_RENDER_DISTANCE = 12;
    private static final int MAX_SIMULATION_DISTANCE = 10;
    private static final int SAFE_SIMULATION_DISTANCE = 8;
    private static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private static final Pattern GL_DEBUG_PATTERN = Pattern.compile("(?m)^glDebugVerbosity:[1-9][0-9]*$");
    private static final Pattern RENDER_DISTANCE_PATTERN = Pattern.compile("(?m)^(renderDistance:)([0-9]+)$");
    private static final Pattern SIMULATION_DISTANCE_PATTERN = Pattern.compile("(?m)^(simulationDistance:)([0-9]+)$");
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

        int halfCpus = Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
        int minWorkers = Math.max(2, Math.min(4, halfCpus));
        int maxWorkers = Math.max(4, Math.min(6, halfCpus));
        boolean changed = false;
        try {
            changed |= tuneOptionsTxt(gameDir.resolve("options.txt"));
            changed |= tuneSodiumOptions(gameDir.resolve("config/sodium-options.json"), minWorkers, maxWorkers);
            changed |= tuneFlywheelWorkers(gameDir.resolve("config/flywheel-client.toml"), minWorkers, maxWorkers);
            inspectImmediatelyFast(gameDir.resolve("config/immediatelyfast.json"));
            inspectModernFix(gameDir.resolve("config/modernfix-mixins.properties"));

            Files.createDirectories(gameDir);
            Files.writeString(marker, "applied\n", StandardCharsets.UTF_8);
            if (changed) {
                LOGGER.info("Applied one-time Karma FPS v2 defaults (workers=[{}, {}]) in {}", minWorkers, maxWorkers, gameDir);
            } else {
                LOGGER.info("Karma FPS v2 defaults marker written (no changes needed) in {}", gameDir);
            }
        } catch (IOException e) {
            LOGGER.warn("Could not apply Karma FPS defaults: {}", e.getMessage());
        }
    }

    private static boolean tuneOptionsTxt(Path optionsFile) throws IOException {
        if (!Files.isRegularFile(optionsFile)) {
            return false;
        }
        String text = Files.readString(optionsFile, StandardCharsets.UTF_8);
        String updated = GL_DEBUG_PATTERN.matcher(text).replaceAll("glDebugVerbosity:0");
        boolean changed = !updated.equals(text);
        if (changed) {
            LOGGER.info("Set glDebugVerbosity:0 in options.txt to reduce OpenGL/Zink overhead");
        }

        String rdUpdated = capOptionInt(updated, RENDER_DISTANCE_PATTERN, MAX_RENDER_DISTANCE, SAFE_RENDER_DISTANCE, "renderDistance");
        if (!rdUpdated.equals(updated)) {
            updated = rdUpdated;
            changed = true;
        }
        String sdUpdated = capOptionInt(updated, SIMULATION_DISTANCE_PATTERN, MAX_SIMULATION_DISTANCE, SAFE_SIMULATION_DISTANCE, "simulationDistance");
        if (!sdUpdated.equals(updated)) {
            updated = sdUpdated;
            changed = true;
        }
        if (changed) {
            Files.writeString(optionsFile, updated, StandardCharsets.UTF_8);
        }
        return changed;
    }

    private static String capOptionInt(String text, Pattern pattern, int maxAllowed, int safeValue, String name) {
        Matcher matcher = pattern.matcher(text);
        if (!matcher.find()) {
            return text;
        }
        int current;
        try {
            current = Integer.parseInt(matcher.group(2));
        } catch (NumberFormatException e) {
            return text;
        }
        if (current <= maxAllowed) {
            return text;
        }
        LOGGER.info("Capped {} from {} to {} in options.txt to prevent GPU/server freezes", name, current, safeValue);
        return matcher.replaceFirst(Matcher.quoteReplacement(matcher.group(1) + safeValue));
    }

    private static boolean tuneSodiumOptions(Path sodiumFile, int minWorkers, int maxWorkers) throws IOException {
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
        if (perf == null) {
            return false;
        }
        boolean changed = false;
        if (perf.has("chunk_builder_threads") && perf.get("chunk_builder_threads").isJsonPrimitive()) {
            try {
                int current = perf.get("chunk_builder_threads").getAsInt();
                // Respect explicit 0 (auto/disabled); clamp positive values into [minWorkers, maxWorkers].
                if (current > 0) {
                    int clamped = Math.max(minWorkers, Math.min(maxWorkers, current));
                    if (clamped != current) {
                        perf.addProperty("chunk_builder_threads", clamped);
                        LOGGER.info("Clamped Sodium chunk_builder_threads from {} to {} (range [{}, {}])", current, clamped, minWorkers, maxWorkers);
                        changed = true;
                    }
                }
            } catch (Exception ignored) {}
        }
        changed |= enableBoolIfFalse(perf, "use_fog_occlusion");
        changed |= enableBoolIfFalse(perf, "animate_only_visible_textures");
        changed |= enableBoolIfFalse(perf, "use_entity_culling");
        if (changed) {
            Files.writeString(sodiumFile, PRETTY_GSON.toJson(root) + "\n", StandardCharsets.UTF_8);
        }
        return changed;
    }

    private static boolean enableBoolIfFalse(JsonObject obj, String key) {
        if (!obj.has(key) || !obj.get(key).isJsonPrimitive()) {
            return false;
        }
        try {
            if (!obj.get(key).getAsBoolean()) {
                obj.addProperty(key, true);
                LOGGER.info("Enabled Sodium performance.{} = true", key);
                return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    private static boolean tuneFlywheelWorkers(Path flywheelFile, int minWorkers, int maxWorkers) throws IOException {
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
        // Respect explicit 0 (disabled) and -1 (unmatched by regex); clamp positive values into [minWorkers, maxWorkers].
        if (current <= 0) {
            return false;
        }
        int clamped = Math.max(minWorkers, Math.min(maxWorkers, current));
        if (clamped == current) {
            return false;
        }
        String updated = matcher.replaceFirst(Matcher.quoteReplacement(matcher.group(1) + clamped));
        if (!updated.equals(text)) {
            Files.writeString(flywheelFile, updated, StandardCharsets.UTF_8);
            LOGGER.info("Clamped Flywheel workerThreads from {} to {} (range [{}, {}])", current, clamped, minWorkers, maxWorkers);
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
