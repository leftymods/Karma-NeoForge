package net.neoforged.neoforge.client;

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
    private static final String GC_MARKER = ".karma-gc-defaults-v2";
    private static final String G1_TUNING_FLAGS = "-XX:G1HeapRegionSize=16M -XX:InitiatingHeapOccupancyPercent=35 -XX:G1ReservePercent=15 -XX:MaxGCPauseMillis=25 -XX:+ParallelRefProcEnabled -XX:+UseStringDeduplication -XX:+DisableExplicitGC";
    private static final String ED_REL = "net/neoforged/fancymodloader/earlydisplay/4.0.45-karma/earlydisplay-4.0.45-karma.jar";
    private static final String ED_COORD = "net.neoforged.fancymodloader:earlydisplay:4.0.45-karma";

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
        if (patchJson != null && version != null && !version.isBlank()) {
            ensureEarlyDisplayForPrism(patchJson, version);
        }
        applyGcTuningOnce(gameDir, patchJson, version);
        ensureZinkRuntime(gameDir, version);
    }

    /**
     * Downloads and extracts Mesa3D Zink (opengl32.dll + libgallium_wgl.dll) into <gameDir>/karma-vulkan/
     * when Vulkan is enabled and the runtime is missing. Takes effect on the next launch.
     */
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
            HttpClient client = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .connectTimeout(Duration.ofSeconds(15))
                    .build();
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(120))
                    .header("User-Agent", "Karma-NeoForge/" + (version == null ? "dev" : version))
                    .GET()
                    .build();
            HttpResponse<Path> resp = client.send(req, HttpResponse.BodyHandlers.ofFile(tmp));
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
            if (!e.isDirectory() && e.getName().replace('\\', '/').endsWith("/" + fileName) || e.getName().equalsIgnoreCase(fileName)) {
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
     * Safely applies G1GC anti-stutter flags once across ALL launchers:
     * - Prism / Halky / MultiMC: appends to instance.cfg JvmArgs=
     * - TLauncher / Official Minecraft Launcher: adds to versions/<ver>/<ver>.json arguments.jvm
     * Always preserves existing -Xmx/-Xms and skips if ZGC/Shenandoah or G1HeapRegionSize is already set.
     */
    private static void applyGcTuningOnce(Path gameDir, Path patchJson, String version) {
        try {
            Path marker = gameDir.resolve(GC_MARKER);
            if (Files.exists(marker)) return;

            if (patchJson != null) {
                Path instanceRoot = patchJson.toAbsolutePath().normalize().getParent().getParent();
                Path cfg = instanceRoot.resolve("instance.cfg");
                if (Files.isRegularFile(cfg)) {
                    String text = Files.readString(cfg, StandardCharsets.UTF_8);
                    if (text.contains("UseZGC") || text.contains("UseShenandoahGC") || text.contains("G1HeapRegionSize")) {
                        Files.writeString(marker, "skipped-custom-gc\n", StandardCharsets.UTF_8);
                        return;
                    }
                    String updated = text;
                    if (updated.contains("OverrideJavaArgs=false")) {
                        updated = updated.replace("OverrideJavaArgs=false", "OverrideJavaArgs=true");
                    }
                    if (updated.contains("JvmArgs=")) {
                        updated = updated.replaceFirst("(?m)^JvmArgs=(.*)$", "JvmArgs=$1 " + G1_TUNING_FLAGS);
                    } else {
                        updated = updated + (updated.endsWith("\n") ? "" : "\n")
                                + "OverrideJavaArgs=true\nJvmArgs=" + G1_TUNING_FLAGS + "\n";
                    }
                    Files.writeString(cfg, updated, StandardCharsets.UTF_8);
                    Files.writeString(marker, "applied-prism\n", StandardCharsets.UTF_8);
                    LOGGER.info("Applied Karma G1GC anti-stutter flags to {} (takes effect next launch)", cfg.getFileName());
                    return;
                }
            }

            // TLauncher / Official Minecraft Launcher: patch versions/<ver>/<ver>.json arguments.jvm
            Path versionsDir = gameDir.resolve("versions");
            if (Files.isDirectory(versionsDir) && version != null && !version.isBlank()) {
                try (var stream = Files.list(versionsDir)) {
                    for (Path verDir : stream.toList()) {
                        String dirName = verDir.getFileName().toString();
                        if (!dirName.contains(version) && !dirName.toLowerCase(java.util.Locale.ROOT).contains("neoforge")) {
                            continue;
                        }
                        Path jsonFile = verDir.resolve(dirName + ".json");
                        if (!Files.isRegularFile(jsonFile)) continue;
                        String raw = Files.readString(jsonFile, StandardCharsets.UTF_8);
                        if (raw.contains("UseZGC") || raw.contains("UseShenandoahGC") || raw.contains("G1HeapRegionSize")) {
                            Files.writeString(marker, "skipped-custom-gc\n", StandardCharsets.UTF_8);
                            return;
                        }
                        JsonObject root = JsonParser.parseString(raw).getAsJsonObject();
                        JsonObject args = root.has("arguments") && root.get("arguments").isJsonObject()
                                ? root.getAsJsonObject("arguments") : new JsonObject();
                        JsonArray jvm = args.has("jvm") && args.get("jvm").isJsonArray()
                                ? args.getAsJsonArray("jvm") : new JsonArray();
                        for (String flag : G1_TUNING_FLAGS.split(" ")) {
                            jvm.add(flag);
                        }
                        args.add("jvm", jvm);
                        root.add("arguments", args);
                        Path tmp = Files.createTempFile(verDir, "karma-ver-", ".tmp");
                        try {
                            Files.writeString(tmp, root.toString(), StandardCharsets.UTF_8);
                            Files.move(tmp, jsonFile, StandardCopyOption.REPLACE_EXISTING);
                        } finally {
                            Files.deleteIfExists(tmp);
                        }
                        Files.writeString(marker, "applied-launcher\n", StandardCharsets.UTF_8);
                        LOGGER.info("Applied Karma G1GC anti-stutter flags to {} (takes effect next launch)", jsonFile.getFileName());
                        return;
                    }
                }
            }
        } catch (Exception e) {
            LOGGER.warn("Could not apply Karma G1GC defaults: {}", e.getMessage());
        }
    }

    private static void ensureEarlyDisplayForPrism(Path patchJson, String version) {
        try {
            if (!Files.isRegularFile(patchJson)) return;
            Path instanceRoot = patchJson.toAbsolutePath().normalize().getParent().getParent();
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
                HttpClient client = HttpClient.newBuilder()
                        .followRedirects(HttpClient.Redirect.NORMAL)
                        .connectTimeout(Duration.ofSeconds(15))
                        .build();
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(45))
                        .header("User-Agent", "Karma-NeoForge/" + version)
                        .GET()
                        .build();
                HttpResponse<Path> resp = client.send(req, HttpResponse.BodyHandlers.ofFile(tmp));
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
