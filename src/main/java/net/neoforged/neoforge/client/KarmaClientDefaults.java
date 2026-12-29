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
import javax.swing.BorderFactory;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.SwingUtilities;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Applies safe, one-time Karma performance defaults to a client instance,
 * and self-installs the bundled earlydisplay-4.0.45-karma.jar after an OTA upgrade from 306.
 */
public final class KarmaClientDefaults {
    private static final Logger LOGGER = LoggerFactory.getLogger(KarmaClientDefaults.class);
    private static final AtomicBoolean APPLIED = new AtomicBoolean(false);
    private static final String MARKER = ".karma-perf-defaults-v1";
    private static final String ED_REL = "net/neoforged/fancymodloader/earlydisplay/4.0.45-karma/earlydisplay-4.0.45-karma.jar";
    private static final String ED_COORD = "net.neoforged.fancymodloader:earlydisplay:4.0.45-karma";

    private KarmaClientDefaults() {}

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
