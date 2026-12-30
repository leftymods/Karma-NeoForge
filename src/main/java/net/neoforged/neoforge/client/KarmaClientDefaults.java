package net.neoforged.neoforge.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.awt.BorderLayout;
import java.awt.GraphicsEnvironment;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import javax.swing.BorderFactory;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.SwingUtilities;
import net.neoforged.neoforge.internal.KarmaBetaConfig;
import net.neoforged.neoforge.internal.KarmaVulkanBackend;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Applies safe, one-time Karma performance defaults to a client instance,
 * self-installs the bundled earlydisplay-4.0.45-karma.jar after an OTA upgrade from 306,
 * and downloads the Mesa3D Zink runtime for Vulkan-on-OpenGL when missing.
 */
public final class KarmaClientDefaults {
    private static final Logger LOGGER = LoggerFactory.getLogger(KarmaClientDefaults.class);
    private static final AtomicBoolean APPLIED = new AtomicBoolean(false);
    private static volatile boolean zinkInstalledThisRun = false;
    private static final String MARKER = ".karma-perf-defaults-v1";
    private static final String INV_PERF_MARKER = ".karma-inv-perf-v1";
    private static final String GC_CLEANUP_MARKER = ".karma-gc-cleanup-v3";
    private static final String[] LEGACY_G1_FLAGS = {
        "-XX:G1HeapRegionSize=16M",
        "-XX:InitiatingHeapOccupancyPercent=35",
        "-XX:G1ReservePercent=15",
        "-XX:MaxGCPauseMillis=25",
        "-XX:MaxGCPauseMillis=35",
        "-XX:+ParallelRefProcEnabled",
        "-XX:+UseStringDeduplication",
        "-XX:+DisableExplicitGC",
        "-XX:G1NewSizePercent=30",
        "-XX:G1MaxNewSizePercent=40",
        "-XX:G1MixedGCCountTarget=4"
    };
    private static final String ED_REL = "net/neoforged/fancymodloader/earlydisplay/4.0.45-karma/earlydisplay-4.0.45-karma.jar";
    private static final String ED_COORD = "net.neoforged.fancymodloader:earlydisplay:4.0.45-karma";
    private static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    private KarmaClientDefaults() {}

    public static boolean wasZinkInstalledThisRun() {
        return zinkInstalledThisRun;
    }

    public static void applyOnce(Path gameDir) {
        applyOnce(gameDir, null, null);
    }

    public static void applyOnce(Path gameDir, Path patchJson, String version) {
        if (gameDir == null || !APPLIED.compareAndSet(false, true)) {
            return;
        }
        try {
            Path marker = gameDir.resolve(MARKER);
            if (!Files.exists(marker)) {
                replaceOnce(gameDir.resolve("options.txt"), "syncChunkWrites:true", "syncChunkWrites:false");
                replaceOnce(gameDir.resolve("options.txt"), "menuBackgroundBlurriness:5", "menuBackgroundBlurriness:0");
                replaceOnce(gameDir.resolve("config/fml.toml"), "disableConfigWatcher = false", "disableConfigWatcher = true");
                replaceOnce(gameDir.resolve("config/jei/client/jei-client.ini"), "tooltipSearchMode = ENABLED", "tooltipSearchMode = REQUIRE_PREFIX");
                replaceOnce(gameDir.resolve("config/watut-client.toml"), "dontSendDetailedGUIInfo = false", "dontSendDetailedGUIInfo = true");
                replaceOnce(gameDir.resolve("config/emi.css"), "index-source: creative;", "index-source: registered;");
                Files.createDirectories(gameDir);
                Files.writeString(marker, "applied\n", StandardCharsets.UTF_8);
                LOGGER.info("Applied one-time Karma performance defaults in {}", gameDir);
            }
        } catch (IOException e) {
            LOGGER.warn("Could not apply Karma performance defaults: {}", e.getMessage());
        }
        applyInventoryPerfOnce(gameDir);
        if (patchJson != null && version != null && !version.isBlank()) {
            ensureEarlyDisplayForPrism(patchJson, version);
        }
        removeGcTuningOnce(gameDir, patchJson, version);
        ensureZinkRuntime(gameDir, version);
    }

    /**
     * One-time fix for heavy inventory-open lag in modded 1.21.1: disables full-screen GUI blur
     * (menuBackgroundBlurriness >= 1 triggers a multi-pass shader every frame an inventory is open)
     * and sets JEI tooltipSearchMode to REQUIRE_PREFIX to prevent typing/hover stalls.
     */
    private static void applyInventoryPerfOnce(Path gameDir) {
        try {
            Path marker = gameDir.resolve(INV_PERF_MARKER);
            if (Files.exists(marker)) return;
            Path options = gameDir.resolve("options.txt");
            if (Files.isRegularFile(options)) {
                String text = Files.readString(options, StandardCharsets.UTF_8);
                String updated = text.replaceAll("(?m)^menuBackgroundBlurriness:[1-9][0-9]*$", "menuBackgroundBlurriness:0");
                if (!updated.equals(text)) {
                    Files.writeString(options, updated, StandardCharsets.UTF_8);
                    LOGGER.info("Disabled menuBackgroundBlurriness in options.txt to fix inventory-open lag");
                }
            }
            replaceOnce(gameDir.resolve("config/jei/client/jei-client.ini"), "tooltipSearchMode = ENABLED", "tooltipSearchMode = REQUIRE_PREFIX");
            Files.createDirectories(gameDir);
            Files.writeString(marker, "applied\n", StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOGGER.warn("Could not apply inventory-open lag defaults: {}", e.getMessage());
        }
    }

    private static void ensureZinkRuntime(Path gameDir, String version) {
        try {
            if (!KarmaVulkanBackend.isWindows() || !KarmaVulkanBackend.isSystemVulkanAvailable()) return;
            if (!KarmaBetaConfig.isVulkanEnabled()) return;
            if (KarmaVulkanBackend.isZinkRuntimeInstalled(gameDir)) return;

            String verUrl = (version != null && !version.isBlank())
                    ? "https://github.com/leftymods/Karma-NeoForge/releases/download/v" + version + "/karma-vulkan-zink.zip"
                    : null;
            String latestUrl = "https://github.com/leftymods/Karma-NeoForge/releases/latest/download/karma-vulkan-zink.zip";
            JDialog dialog = showDownloadDialog("Karma NeoForge", "Скачиваю Vulkan (Zink)...");
            try {
                Path zip = null;
                if (verUrl != null) zip = downloadZip(verUrl, gameDir, version);
                if (zip == null) zip = downloadZip(latestUrl, gameDir, version);
                if (zip == null) {
                    LOGGER.warn("Could not download karma-vulkan-zink.zip; Vulkan/Zink will use OpenGL fallback");
                    return;
                }
                try {
                    extractZinkZip(zip, KarmaVulkanBackend.zinkDir(gameDir));
                } finally {
                    Files.deleteIfExists(zip);
                }
                if (KarmaVulkanBackend.isZinkRuntimeInstalled(gameDir)) {
                    zinkInstalledThisRun = true;
                    LOGGER.info("Installed Vulkan/Zink runtime into {} (takes effect on next launch)", KarmaVulkanBackend.zinkDir(gameDir));
                }
            } finally {
                closeDialog(dialog);
            }
        } catch (Exception e) {
            LOGGER.warn("Could not install Vulkan/Zink runtime: {}", e.getMessage());
        }
    }

    private static Path downloadZip(String url, Path gameDir, String version) {
        Path tmp = null;
        try {
            Files.createDirectories(gameDir);
            tmp = Files.createTempFile(gameDir, "karma-zink-dl-", ".zip");
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(120))
                    .header("User-Agent", "Karma-NeoForge/" + (version == null ? "dev" : version))
                    .GET()
                    .build();
            HttpResponse<Path> resp = HTTP_CLIENT.send(req, HttpResponse.BodyHandlers.ofFile(tmp));
            if (resp.statusCode() == 200 && Files.size(tmp) > 5_000_000L) {
                return tmp;
            }
            LOGGER.warn("Zink runtime download returned HTTP {} ({} bytes) for {}", resp.statusCode(), Files.size(tmp), url);
            Files.deleteIfExists(tmp);
        } catch (Exception e) {
            LOGGER.warn("Failed to download {}: {}", url, e.getMessage());
            if (tmp != null) {
                try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
            }
        }
        return null;
    }

    private static void extractZinkZip(Path zipFile, Path targetDir) throws IOException {
        Files.createDirectories(targetDir);
        try (ZipFile zip = new ZipFile(zipFile.toFile())) {
            extractZipEntry(zip, "opengl32.dll", targetDir.resolve("opengl32.dll"), 100_000L);
            extractZipEntry(zip, "libgallium_wgl.dll", targetDir.resolve("libgallium_wgl.dll"), 10_000_000L);
        }
    }

    private static void extractZipEntry(ZipFile zip, String fileName, Path target, long minSize) throws IOException {
        ZipEntry found = null;
        var entries = zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry e = entries.nextElement();
            if (e.isDirectory()) continue;
            String name = e.getName().replace('\\', '/');
            if (name.endsWith("/" + fileName) || name.equalsIgnoreCase(fileName)) {
                found = e;
                break;
            }
        }
        if (found == null) {
            throw new IOException("Missing " + fileName + " in Zink archive");
        }
        if (found.getSize() > 0 && found.getSize() < minSize) {
            throw new IOException("Unexpected size for " + fileName + ": " + found.getSize());
        }
        Path tmp = Files.createTempFile(target.getParent(), "karma-zink-", ".tmp");
        try (InputStream in = zip.getInputStream(found)) {
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            if (Files.size(tmp) < minSize) {
                throw new IOException("Extracted " + fileName + " is too small: " + Files.size(tmp));
            }
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /**
     * One-time cleanup that removes legacy Karma G1GC tuning flags so the JVM uses standard
     * default GC settings across ALL launchers (Prism/Halky/MultiMC and TLauncher/Official).
     * Always preserves user -Xmx/-Xms and skips instances with ZGC/Shenandoah.
     */
    private static void removeGcTuningOnce(Path gameDir, Path patchJson, String version) {
        try {
            Path marker = gameDir.resolve(GC_CLEANUP_MARKER);
            if (Files.exists(marker)) return;

            if (patchJson != null) {
                Path instanceRoot = resolveInstanceRoot(patchJson);
                if (instanceRoot != null) {
                    Path cfg = instanceRoot.resolve("instance.cfg");
                    if (Files.isRegularFile(cfg)) {
                        String text = Files.readString(cfg, StandardCharsets.UTF_8);
                        String updated = stripLegacyFlags(text);
                        if (!updated.equals(text)) {
                            Files.writeString(cfg, updated, StandardCharsets.UTF_8);
                            LOGGER.info("Restored standard JVM GC defaults in {} (takes effect next launch)", cfg.getFileName());
                        }
                        Files.writeString(marker, "cleaned-prism\n", StandardCharsets.UTF_8);
                        return;
                    }
                }
            }

            // TLauncher / Official Minecraft Launcher: remove legacy flags from versions/<ver>/<ver>.json arguments.jvm
            Path versionsDir = gameDir.resolve("versions");
            if (Files.isDirectory(versionsDir) && version != null && !version.isBlank()) {
                try (var stream = Files.list(versionsDir)) {
                    boolean matchedExact = false;
                    for (Path verDir : stream.toList()) {
                        String dirName = verDir.getFileName().toString();
                        if (!dirName.contains(version)) {
                            continue;
                        }
                        Path jsonFile = verDir.resolve(dirName + ".json");
                        if (!Files.isRegularFile(jsonFile)) continue;
                        matchedExact = true;
                        String raw = Files.readString(jsonFile, StandardCharsets.UTF_8);
                        JsonObject root = JsonParser.parseString(raw).getAsJsonObject();
                        if (!root.has("arguments") || !root.get("arguments").isJsonObject()) continue;
                        JsonObject args = root.getAsJsonObject("arguments");
                        if (!args.has("jvm") || !args.get("jvm").isJsonArray()) continue;
                        JsonArray jvm = args.getAsJsonArray("jvm");
                        JsonArray cleaned = new JsonArray();
                        boolean changed = false;
                        for (JsonElement el : jvm) {
                            if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isString() && isLegacyG1Flag(el.getAsString())) {
                                changed = true;
                                continue;
                            }
                            cleaned.add(el);
                        }
                        if (changed) {
                            args.add("jvm", cleaned);
                            root.add("arguments", args);
                            Path tmp = Files.createTempFile(verDir, "karma-ver-", ".tmp");
                            try {
                                Files.writeString(tmp, PRETTY_GSON.toJson(root), StandardCharsets.UTF_8);
                                Files.move(tmp, jsonFile, StandardCopyOption.REPLACE_EXISTING);
                            } finally {
                                Files.deleteIfExists(tmp);
                            }
                            LOGGER.info("Restored standard JVM GC defaults in {} (takes effect next launch)", jsonFile.getFileName());
                        }
                    }
                    if (matchedExact) {
                        Files.writeString(marker, "cleaned-launcher\n", StandardCharsets.UTF_8);
                    }
                }
            }
        } catch (Exception e) {
            LOGGER.warn("Could not restore standard JVM GC defaults: {}", e.getMessage());
        }
    }

    private static boolean isLegacyG1Flag(String token) {
        for (String flag : LEGACY_G1_FLAGS) {
            if (flag.equals(token)) return true;
        }
        return false;
    }

    private static Path resolveInstanceRoot(Path patchJson) {
        Path norm = patchJson.toAbsolutePath().normalize();
        Path parent = norm.getParent();
        return parent != null ? parent.getParent() : null;
    }

    private static String stripLegacyFlags(String text) {
        String newline = text.contains("\r\n") ? "\r\n" : "\n";
        String[] lines = text.split("\\r?\\n", -1);
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.startsWith("JvmArgs=")) {
                String value = line.substring("JvmArgs=".length());
                String[] tokens = value.trim().isEmpty() ? new String[0] : value.trim().split("\\s+");
                StringBuilder kept = new StringBuilder();
                for (String token : tokens) {
                    if (!isLegacyG1Flag(token)) {
                        if (kept.length() > 0) kept.append(' ');
                        kept.append(token);
                    }
                }
                line = "JvmArgs=" + kept;
            }
            if (i > 0) out.append(newline);
            out.append(line);
        }
        return out.toString();
    }

    private static void ensureEarlyDisplayForPrism(Path patchJson, String version) {
        try {
            if (!Files.isRegularFile(patchJson)) return;
            Path instanceRoot = resolveInstanceRoot(patchJson);
            if (instanceRoot == null) return;
            Path customLibs = instanceRoot.resolve("custom-libraries");
            Path edTarget = customLibs.resolve(ED_REL);
            Path installer = customLibs.resolve("net/neoforged/neoforge").resolve(version).resolve("neoforge-" + version + "-installer.jar");
            if (!Files.isRegularFile(edTarget)) {
                JDialog dialog = showDownloadDialog("Karma NeoForge", "Скачиваю библиотеки...");
                try {
                    boolean downloaded = downloadFromGitHub(version, edTarget);
                    if (!downloaded && Files.isRegularFile(installer)) {
                        try (JarFile jar = new JarFile(installer.toFile())) {
                            JarEntry entry = jar.getJarEntry("maven/" + ED_REL);
                            if (entry != null) {
                                Files.createDirectories(edTarget.getParent());
                                Path tmp = Files.createTempFile(edTarget.getParent(), "karma-ed-", ".tmp");
                                try (InputStream in = jar.getInputStream(entry)) {
                                    Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
                                    Files.move(tmp, edTarget, StandardCopyOption.REPLACE_EXISTING);
                                } finally {
                                    Files.deleteIfExists(tmp);
                                }
                                LOGGER.info("Extracted {} from local installer fallback {}", ED_REL, installer.getFileName());
                            }
                        }
                    }
                } finally {
                    closeDialog(dialog);
                }
            }
            if (!Files.isRegularFile(edTarget)) return;
            String raw = Files.readString(patchJson, StandardCharsets.UTF_8);
            if (raw.contains(ED_COORD)) return;
            JsonObject patch = JsonParser.parseString(raw).getAsJsonObject();
            String sha1 = sha1(edTarget);
            long size = Files.size(edTarget);
            JsonObject edEntry = new JsonObject();
            edEntry.addProperty("name", ED_COORD);
            JsonObject artifact = new JsonObject();
            artifact.addProperty("url", edTarget.toUri().toASCIIString());
            artifact.addProperty("path", ED_REL);
            artifact.addProperty("sha1", sha1);
            artifact.addProperty("size", size);
            JsonObject downloads = new JsonObject();
            downloads.add("artifact", artifact);
            edEntry.add("downloads", downloads);
            boolean updated = replaceEarlyDisplay(patch, "libraries", edEntry)
                    | replaceEarlyDisplay(patch, "mavenFiles", edEntry);
            if (updated) {
                Path tmp = Files.createTempFile(patchJson.getParent(), "karma-patch-", ".tmp");
                try {
                    Files.writeString(tmp, patch.toString(), StandardCharsets.UTF_8);
                    Files.move(tmp, patchJson, StandardCopyOption.REPLACE_EXISTING);
                } finally {
                    Files.deleteIfExists(tmp);
                }
                LOGGER.info("Updated {} to use {} (takes effect next launch)", patchJson.getFileName(), ED_COORD);
            }
        } catch (Exception e) {
            LOGGER.warn("Could not self-install custom earlydisplay: {}", e.getMessage());
        }
    }

    private static boolean replaceEarlyDisplay(JsonObject patch, String key, JsonObject replacement) {
        if (!patch.has(key) || !patch.get(key).isJsonArray()) return false;
        JsonArray arr = patch.getAsJsonArray(key);
        boolean changed = false;
        for (int i = 0; i < arr.size(); i++) {
            JsonElement el = arr.get(i);
            if (el.isJsonObject() && el.getAsJsonObject().has("name")) {
                String name = el.getAsJsonObject().get("name").getAsString();
                if (name.startsWith("net.neoforged.fancymodloader:earlydisplay:")) {
                    arr.set(i, replacement.deepCopy());
                    changed = true;
                }
            }
        }
        return changed;
    }

    private static boolean downloadFromGitHub(String version, Path target) {
        String url = "https://github.com/leftymods/Karma-NeoForge/releases/download/v" + version + "/earlydisplay-4.0.45-karma.jar";
        try {
            Files.createDirectories(target.getParent());
            Path tmp = Files.createTempFile(target.getParent(), "karma-ed-dl-", ".tmp");
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(45))
                        .header("User-Agent", "Karma-NeoForge/" + version)
                        .GET()
                        .build();
                HttpResponse<Path> resp = HTTP_CLIENT.send(req, HttpResponse.BodyHandlers.ofFile(tmp));
                if (resp.statusCode() == 200 && Files.size(tmp) > 100_000) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                    LOGGER.info("Downloaded {} from GitHub ({} bytes)", ED_REL, Files.size(target));
                    return true;
                }
                LOGGER.warn("GitHub library download returned HTTP {} for {}", resp.statusCode(), url);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (Exception e) {
            LOGGER.warn("Failed to download {} from GitHub: {}", url, e.getMessage());
        }
        return false;
    }

    private static JDialog showDownloadDialog(String title, String message) {
        if (GraphicsEnvironment.isHeadless()) return null;
        try {
            JDialog[] holder = new JDialog[1];
            SwingUtilities.invokeAndWait(() -> {
                JDialog d = new JDialog();
                d.setTitle(title);
                JPanel panel = new JPanel(new BorderLayout(0, 8));
                panel.setBorder(BorderFactory.createEmptyBorder(14, 18, 14, 18));
                panel.add(new JLabel(message), BorderLayout.NORTH);
                JProgressBar bar = new JProgressBar();
                bar.setIndeterminate(true);
                panel.add(bar, BorderLayout.CENTER);
                d.setContentPane(panel);
                d.pack();
                d.setSize(Math.max(280, d.getWidth()), d.getHeight());
                d.setLocationRelativeTo(null);
                d.setAlwaysOnTop(true);
                d.setVisible(true);
                holder[0] = d;
            });
            return holder[0];
        } catch (Exception ignored) {
            return null;
        }
    }

    private static void closeDialog(JDialog dialog) {
        if (dialog == null) return;
        SwingUtilities.invokeLater(dialog::dispose);
    }

    private static String sha1(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-1");
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) != -1;) digest.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : digest.digest()) sb.append(String.format("%02x", b & 255));
        return sb.toString();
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
