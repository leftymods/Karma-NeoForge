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
 * Applies safe, one-time FPS and anti-freeze defaults guarded by {@code .karma-fps-v3}.
 * Runs BEFORE GLFW/GL context creation so {@code glDebugVerbosity:0} and Sodium staging
 * buffer fixes take effect on the very first launch.
 */
public final class KarmaFpsDefaults {
    private static final Logger LOGGER = LoggerFactory.getLogger(KarmaFpsDefaults.class);
    private static final AtomicBoolean APPLIED = new AtomicBoolean(false);
    private static final String MARKER = ".karma-fps-v3";
    private static final int MAX_RENDER_DISTANCE = 12;
    private static final int SAFE_RENDER_DISTANCE = 12;
    private static final int MAX_SIMULATION_DISTANCE = 8;
    private static final int SAFE_SIMULATION_DISTANCE = 8;
    private static final int MAX_SHADOW_DISTANCE = 8;
    private static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private static final Pattern GL_DEBUG_PATTERN = Pattern.compile("(?m)^glDebugVerbosity:[1-9][0-9]*$");
    private static final Pattern RENDER_DISTANCE_PATTERN = Pattern.compile("(?m)^(renderDistance:)([0-9]+)$");
    private static final Pattern SIMULATION_DISTANCE_PATTERN = Pattern.compile("(?m)^(simulationDistance:)([0-9]+)$");
    private static final Pattern ENTITY_DISTANCE_PATTERN = Pattern.compile("(?m)^(entityDistanceScaling:)([0-9]+(?:\\.[0-9]+)?)$");
    private static final Pattern PARTICLES_PATTERN = Pattern.compile("(?m)^(particles:)0$");
    private static final Pattern BIOME_BLEND_PATTERN = Pattern.compile("(?m)^(biomeBlendRadius:)([0-9]+)$");
    private static final Pattern RENDER_CLOUDS_PATTERN = Pattern.compile("(?m)^(renderClouds:)\"true\"$");
    private static final Pattern FLYWHEEL_WORKERS_PATTERN = Pattern.compile("(?m)^(workerThreads\\s*=\\s*)([0-9]+)\\s*$");
    private static final Pattern FLYWHEEL_LIGHT_PATTERN = Pattern.compile("(?m)^(lightSmoothness\\s*=\\s*)\"SMOOTH\"\\s*$");
    private static final Pattern IRIS_SHADOW_PATTERN = Pattern.compile("(?m)^(maxShadowRenderDistance=)([0-9]+)\\s*$");

    private KarmaFpsDefaults() {}

    public static void applyOnce(Path gameDir) {
        if (gameDir == null || !APPLIED.compareAndSet(false, true)) {
            return;
        }
        Path marker = gameDir.resolve(MARKER);
        if (Files.exists(marker)) {
            return;
        }

        // Leave generous CPU headroom for Render thread, Server thread, Zink driver & GC.
        int cpus = Math.max(2, Runtime.getRuntime().availableProcessors());
        int minWorkers = 2;
        int maxWorkers = Math.max(2, Math.min(4, cpus / 4));
        boolean shadersEnabled = isIrisShadersEnabled(gameDir.resolve("config/iris.properties"));
        boolean changed = false;
        try {
            changed |= tuneOptionsTxt(gameDir.resolve("options.txt"), shadersEnabled);
            changed |= tuneIrisProperties(gameDir.resolve("config/iris.properties"));
            changed |= tuneSodiumOptions(gameDir.resolve("config/sodium-options.json"), minWorkers, maxWorkers);
            changed |= tuneFlywheelConfig(gameDir.resolve("config/flywheel-client.toml"), minWorkers, maxWorkers);

            Files.createDirectories(gameDir);
            Files.writeString(marker, "applied\n", StandardCharsets.UTF_8);
            if (changed) {
                LOGGER.info("Applied one-time Karma FPS v3 defaults (workers=[{}, {}], shaders={}) in {}",
                        minWorkers, maxWorkers, shadersEnabled, gameDir);
            } else {
                LOGGER.info("Karma FPS v3 defaults marker written (no changes needed) in {}", gameDir);
            }
        } catch (IOException e) {
            LOGGER.warn("Could not apply Karma FPS v3 defaults: {}", e.getMessage());
        }
    }

    private static boolean isIrisShadersEnabled(Path irisFile) {
        if (!Files.isRegularFile(irisFile)) return false;
        try {
            String text = Files.readString(irisFile, StandardCharsets.UTF_8);
            return text.contains("enableShaders=true");
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean tuneOptionsTxt(Path optionsFile, boolean shadersEnabled) throws IOException {
        if (!Files.isRegularFile(optionsFile)) {
            return false;
        }
        String text = Files.readString(optionsFile, StandardCharsets.UTF_8);
        String updated = GL_DEBUG_PATTERN.matcher(text).replaceAll("glDebugVerbosity:0");
        updated = capOptionInt(updated, RENDER_DISTANCE_PATTERN, MAX_RENDER_DISTANCE, SAFE_RENDER_DISTANCE, "renderDistance");
        updated = capOptionInt(updated, SIMULATION_DISTANCE_PATTERN, MAX_SIMULATION_DISTANCE, SAFE_SIMULATION_DISTANCE, "simulationDistance");
        updated = capOptionDouble(updated, ENTITY_DISTANCE_PATTERN, 0.75, "0.75", "entityDistanceScaling");
        updated = capOptionInt(updated, BIOME_BLEND_PATTERN, 1, 1, "biomeBlendRadius");
        String partUpdated = PARTICLES_PATTERN.matcher(updated).replaceAll("$11");
        if (!partUpdated.equals(updated)) {
            updated = partUpdated;
            LOGGER.info("Lowered particles from All (0) to Decreased (1) in options.txt");
        }
        if (shadersEnabled) {
            String cloudsUpdated = RENDER_CLOUDS_PATTERN.matcher(updated).replaceAll("$1\"fast\"");
            if (!cloudsUpdated.equals(updated)) {
                updated = cloudsUpdated;
                LOGGER.info("Set renderClouds:\"fast\" while Iris shaders are enabled");
            }
        }
        if (!updated.equals(text)) {
            Files.writeString(optionsFile, updated, StandardCharsets.UTF_8);
            return true;
        }
        return false;
    }

    private static boolean tuneIrisProperties(Path irisFile) throws IOException {
        if (!Files.isRegularFile(irisFile)) {
            return false;
        }
        String text = Files.readString(irisFile, StandardCharsets.UTF_8);
        Matcher matcher = IRIS_SHADOW_PATTERN.matcher(text);
        if (!matcher.find()) {
            return false;
        }
        int current;
        try {
            current = Integer.parseInt(matcher.group(2));
        } catch (NumberFormatException e) {
            return false;
        }
        if (current <= MAX_SHADOW_DISTANCE) {
            return false;
        }
        String updated = matcher.replaceFirst(Matcher.quoteReplacement(matcher.group(1) + MAX_SHADOW_DISTANCE));
        if (!updated.equals(text)) {
            Files.writeString(irisFile, updated, StandardCharsets.UTF_8);
            LOGGER.info("Capped Iris maxShadowRenderDistance from {} to {} (massive shader FPS gain)", current, MAX_SHADOW_DISTANCE);
            return true;
        }
        return false;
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
        LOGGER.info("Capped {} from {} to {} in options.txt", name, current, safeValue);
        return matcher.replaceFirst(Matcher.quoteReplacement(matcher.group(1) + safeValue));
    }

    private static String capOptionDouble(String text, Pattern pattern, double maxAllowed, String safeText, String name) {
        Matcher matcher = pattern.matcher(text);
        if (!matcher.find()) {
            return text;
        }
        double current;
        try {
            current = Double.parseDouble(matcher.group(2));
        } catch (NumberFormatException e) {
            return text;
        }
        if (current <= maxAllowed + 1e-6) {
            return text;
        }
        LOGGER.info("Capped {} from {} to {} in options.txt", name, current, safeText);
        return matcher.replaceFirst(Matcher.quoteReplacement(matcher.group(1) + safeText));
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
        boolean changed = false;

        JsonObject perf = root.has("performance") && root.get("performance").isJsonObject()
                ? root.getAsJsonObject("performance")
                : null;
        if (perf != null) {
            if (perf.has("chunk_builder_threads") && perf.get("chunk_builder_threads").isJsonPrimitive()) {
                try {
                    int current = perf.get("chunk_builder_threads").getAsInt();
                    if (current > 0) {
                        int clamped = Math.max(minWorkers, Math.min(maxWorkers, current));
                        if (clamped != current) {
                            perf.addProperty("chunk_builder_threads", clamped);
                            LOGGER.info("Clamped Sodium chunk_builder_threads from {} to {} (range [{}, {}])",
                                    current, clamped, minWorkers, maxWorkers);
                            changed = true;
                        }
                    }
                } catch (Exception ignored) {}
            }
            changed |= enableBoolIfFalse(perf, "use_fog_occlusion");
            changed |= enableBoolIfFalse(perf, "animate_only_visible_textures");
            changed |= enableBoolIfFalse(perf, "use_entity_culling");
        }

        // Critical fix for Zink 214 MiB BAR (heap=3) 2 MiB allocation failures & microstutters:
        JsonObject adv = root.has("advanced") && root.get("advanced").isJsonObject()
                ? root.getAsJsonObject("advanced")
                : null;
        if (adv != null) {
            changed |= disableBoolIfTrue(adv, "use_advanced_staging_buffers");
            if (adv.has("cpu_render_ahead_limit") && adv.get("cpu_render_ahead_limit").isJsonPrimitive()) {
                try {
                    int current = adv.get("cpu_render_ahead_limit").getAsInt();
                    if (current > 2) {
                        adv.addProperty("cpu_render_ahead_limit", 2);
                        LOGGER.info("Lowered Sodium advanced.cpu_render_ahead_limit from {} to 2", current);
                        changed = true;
                    }
                } catch (Exception ignored) {}
            }
        }

        if (changed) {
            Files.writeString(sodiumFile, PRETTY_GSON.toJson(root) + "\n", StandardCharsets.UTF_8);
        }
        return changed;
    }

    private static boolean enableBoolIfFalse(JsonObject obj, String key) {
        if (!obj.has(key) || !obj.get(key).isJsonPrimitive()) return false;
        try {
            if (!obj.get(key).getAsBoolean()) {
                obj.addProperty(key, true);
                LOGGER.info("Enabled Sodium performance.{} = true", key);
                return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    private static boolean disableBoolIfTrue(JsonObject obj, String key) {
        if (!obj.has(key) || !obj.get(key).isJsonPrimitive()) return false;
        try {
            if (obj.get(key).getAsBoolean()) {
                obj.addProperty(key, false);
                LOGGER.info("Disabled Sodium advanced.{} = false (prevents Zink BAR heap=3 freezes)", key);
                return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    private static boolean tuneFlywheelConfig(Path flywheelFile, int minWorkers, int maxWorkers) throws IOException {
        if (!Files.isRegularFile(flywheelFile)) {
            return false;
        }
        String text = Files.readString(flywheelFile, StandardCharsets.UTF_8);
        String updated = text;
        Matcher matcher = FLYWHEEL_WORKERS_PATTERN.matcher(updated);
        if (matcher.find()) {
            try {
                int current = Integer.parseInt(matcher.group(2));
                if (current > 0) {
                    int clamped = Math.max(minWorkers, Math.min(maxWorkers, current));
                    if (clamped != current) {
                        updated = matcher.replaceFirst(Matcher.quoteReplacement(matcher.group(1) + clamped));
                        LOGGER.info("Clamped Flywheel workerThreads from {} to {} (range [{}, {}])",
                                current, clamped, minWorkers, maxWorkers);
                    }
                }
            } catch (NumberFormatException ignored) {}
        }
        Matcher lightMatcher = FLYWHEEL_LIGHT_PATTERN.matcher(updated);
        if (lightMatcher.find()) {
            updated = lightMatcher.replaceFirst(Matcher.quoteReplacement(lightMatcher.group(1) + "\"TRI_LINEAR\""));
            LOGGER.info("Lowered Flywheel lightSmoothness from SMOOTH to TRI_LINEAR");
        }
        if (!updated.equals(text)) {
            Files.writeString(flywheelFile, updated, StandardCharsets.UTF_8);
            return true;
        }
        return false;
    }
}
