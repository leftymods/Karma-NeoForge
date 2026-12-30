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
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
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
 * downloads the Mesa3D Zink runtime for Vulkan-on-OpenGL when missing,
 * and installs/configures the custom Karma OpenJDK 21.0.14 runtime on 21.1.310+.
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
    private static final String KARMA_JDK_VERSION = "21.0.14-karma";
    private static final String KARMA_JDK_DIR_NAME = "jdk-21.0.14-karma";
    private static final String KARMA_JDK_ZIP = "karma-jdk21-windows-x64.zip";
    private static final String KARMA_JDK_MARKER = ".karma-jdk-21.0.14-karma";
    private static final String KARMA_JDK_MIN_VERSION = "21.1.310";
    private static final long KARMA_JDK_MIN_ZIP_BYTES = 30_000_000L;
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
        ensureKarmaJdk(gameDir, patchJson, version);
    }

    /** Returns the installed Karma JDK javaw.exe for the given game directory, or null when absent. */
    public static Path installedJavaExecutable(Path gameDir) {
        if (gameDir == null) return null;
        Path jdkDir = gameDir.resolve("karma-jdk").resolve(KARMA_JDK_DIR_NAME);
        return isValidJdkDir(jdkDir) ? jdkDir.resolve("bin").resolve("javaw.exe") : null;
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
            DialogHandle dialog = showDownloadDialog("Karma NeoForge", "Скачиваю Vulkan (Zink)...");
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

    private static void ensureKarmaJdk(Path gameDir, Path patchJson, String version) {
        try {
            if (gameDir == null) return;
            gameDir = gameDir.toAbsolutePath().normalize();
            if (!KarmaVulkanBackend.isWindows()) return;
            KarmaBetaConfig.loadClientIfNeeded(gameDir);
            if (!KarmaBetaConfig.isCustomJavaEnabled()) return;
            if (!isVersionAtLeast(version, KARMA_JDK_MIN_VERSION)) return;

            Path jdkRoot = gameDir.resolve("karma-jdk");
            Path target = jdkRoot.resolve(KARMA_JDK_DIR_NAME);
            Path marker = jdkRoot.resolve(KARMA_JDK_MARKER);
            Path javaw = target.resolve("bin").resolve("javaw.exe");

            cleanupOldJdkBackups(jdkRoot);
            if (isKarmaJdkInstalled(target, marker)) {
                configureLauncherJava(gameDir, patchJson, javaw);
                return;
            }
            if (isValidJdkDir(target)) {
                // Already extracted (for example manually or by an interrupted run): reuse it.
                Files.createDirectories(jdkRoot);
                Files.writeString(marker, KARMA_JDK_VERSION + "\n", StandardCharsets.UTF_8);
                configureLauncherJava(gameDir, patchJson, javaw);
                return;
            }

            String verUrl = (version != null && !version.isBlank())
                    ? "https://github.com/leftymods/Karma-NeoForge/releases/download/v" + version + "/" + KARMA_JDK_ZIP
                    : null;
            String latestUrl = "https://github.com/leftymods/Karma-NeoForge/releases/latest/download/" + KARMA_JDK_ZIP;
            DialogHandle dialog = showDownloadDialog("Karma NeoForge", "Скачиваю Karma JDK 21...");
            try {
                Path zip = null;
                if (verUrl != null) zip = downloadJdkZip(verUrl, gameDir, version);
                if (zip == null) zip = downloadJdkZip(latestUrl, gameDir, version);
                if (zip == null) {
                    LOGGER.warn("Could not download {}; keeping current launcher Java", KARMA_JDK_ZIP);
                    return;
                }
                try {
                    if (installJdkZip(zip, jdkRoot, target, marker) && isKarmaJdkInstalled(target, marker)) {
                        configureLauncherJava(gameDir, patchJson, javaw);
                        LOGGER.info("Installed Karma JDK {} into {} (takes effect on next launch)", KARMA_JDK_VERSION, target);
                    }
                } finally {
                    Files.deleteIfExists(zip);
                }
            } finally {
                closeDialog(dialog);
            }
        } catch (Exception e) {
            LOGGER.warn("Could not install Karma JDK: {}", e.getMessage());
        }
    }

    private static boolean isKarmaJdkInstalled(Path target, Path marker) {
        if (!isValidJdkDir(target) || !Files.isRegularFile(marker)) return false;
        try {
            return Files.readString(marker, StandardCharsets.UTF_8).trim().equals(KARMA_JDK_VERSION);
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean isValidJdkDir(Path dir) {
        return Files.isRegularFile(dir.resolve("bin").resolve("java.exe"))
                && Files.isRegularFile(dir.resolve("bin").resolve("javaw.exe"))
                && Files.isRegularFile(dir.resolve("lib").resolve("modules"))
                && Files.isRegularFile(dir.resolve("release"));
    }

    private static Path downloadJdkZip(String url, Path gameDir, String version) {
        Path tmp = null;
        try {
            Files.createDirectories(gameDir);
            tmp = Files.createTempFile(gameDir, "karma-jdk-dl-", ".zip");
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMinutes(10))
                    .header("User-Agent", "Karma-NeoForge/" + (version == null ? "dev" : version))
                    .GET()
                    .build();
            HttpResponse<Path> resp = HTTP_CLIENT.send(req, HttpResponse.BodyHandlers.ofFile(tmp));
            if (resp.statusCode() == 200 && Files.size(tmp) >= KARMA_JDK_MIN_ZIP_BYTES) {
                return tmp;
            }
            LOGGER.warn("Karma JDK download returned HTTP {} ({} bytes) for {}", resp.statusCode(), Files.size(tmp), url);
            Files.deleteIfExists(tmp);
        } catch (Exception e) {
            LOGGER.warn("Failed to download {}: {}", url, e.getMessage());
            if (tmp != null) {
                try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
            }
        }
        return null;
    }

    private static boolean installJdkZip(Path zipFile, Path jdkRoot, Path target, Path marker) throws IOException {
        jdkRoot = jdkRoot.toAbsolutePath().normalize();
        target = target.toAbsolutePath().normalize();
        marker = marker.toAbsolutePath().normalize();
        Files.createDirectories(jdkRoot);
        Path staging = Files.createTempDirectory(jdkRoot, KARMA_JDK_DIR_NAME + ".tmp-").toAbsolutePath().normalize();
        Path backup = null;
        try {
            extractJdkZip(zipFile, staging);
            if (!isValidJdkDir(staging)) {
                throw new IOException("Extracted Karma JDK is incomplete");
            }
            if (Files.exists(target)) {
                backup = jdkRoot.resolve(KARMA_JDK_DIR_NAME + ".old-" + System.currentTimeMillis());
                try {
                    Files.move(target, backup, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException locked) {
                    LOGGER.warn("Karma JDK directory {} is in use; keeping existing installation ({})", target, locked.getMessage());
                    backup = null;
                    return false;
                }
            }
            try {
                Files.move(staging, target, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException moveFailed) {
                if (backup != null && Files.exists(backup) && !Files.exists(target)) {
                    try { Files.move(backup, target, StandardCopyOption.REPLACE_EXISTING); } catch (IOException ignored) {}
                }
                throw moveFailed;
            }
            Path tmpMarker = Files.createTempFile(jdkRoot, "karma-jdk-marker-", ".tmp");
            try {
                Files.writeString(tmpMarker, KARMA_JDK_VERSION + "\n", StandardCharsets.UTF_8);
                Files.move(tmpMarker, marker, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tmpMarker);
            }
            if (backup != null) deleteRecursivelyQuietly(backup);
            return true;
        } finally {
            deleteRecursivelyQuietly(staging);
        }
    }

    private static void extractJdkZip(Path zipFile, Path staging) throws IOException {
        try (ZipFile zip = new ZipFile(zipFile.toFile())) {
            String prefix = null;
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                if (e.isDirectory()) continue;
                String name = normalizeZipName(e.getName());
                String lower = name.toLowerCase(Locale.ROOT);
                if (lower.equals("bin/java.exe")) {
                    prefix = "";
                    break;
                }
                int idx = lower.indexOf("/bin/java.exe");
                if (idx > 0 && idx + "/bin/java.exe".length() == lower.length()) {
                    prefix = name.substring(0, idx + 1);
                    break;
                }
            }
            if (prefix == null) {
                throw new IOException("Karma JDK archive does not contain bin/java.exe");
            }
            entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                String name = normalizeZipName(e.getName());
                if (!prefix.isEmpty()) {
                    if (!name.startsWith(prefix)) continue;
                    name = name.substring(prefix.length());
                }
                if (name.isEmpty()) continue;
                Path baseDir = staging.toAbsolutePath().normalize();
                Path out = baseDir.resolve(name).toAbsolutePath().normalize();
                if (!out.startsWith(baseDir)) {
                    throw new IOException("Unsafe path in Karma JDK archive: " + e.getName());
                }
                if (e.isDirectory()) {
                    Files.createDirectories(out);
                } else {
                    Path parent = out.getParent();
                    if (parent != null) Files.createDirectories(parent);
                    try (InputStream in = zip.getInputStream(e)) {
                        Files.copy(in, out, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
        }
    }

    private static String normalizeZipName(String raw) {
        String name = raw.replace('\\', '/');
        while (name.startsWith("./")) name = name.substring(2);
        return name;
    }

    private static void cleanupOldJdkBackups(Path jdkRoot) {
        if (!Files.isDirectory(jdkRoot)) return;
        try (var stream = Files.list(jdkRoot)) {
            for (Path p : stream.toList()) {
                String name = p.getFileName().toString();
                if (name.startsWith(KARMA_JDK_DIR_NAME + ".old-") || name.startsWith(KARMA_JDK_DIR_NAME + ".tmp-")) {
                    deleteRecursivelyQuietly(p);
                }
            }
        } catch (IOException ignored) {}
    }

    private static void deleteRecursivelyQuietly(Path path) {
        if (path == null || !Files.exists(path)) return;
        try (var stream = Files.walk(path)) {
            stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    private static void configureLauncherJava(Path gameDir, Path patchJson, Path javaw) {
        String javaPath = javaw.toAbsolutePath().normalize().toString().replace('\\', '/');
        try {
            writeJavaPathMarker(gameDir, javaPath);
        } catch (Exception e) {
            LOGGER.warn("Could not write Karma JDK path marker: {}", e.getMessage());
        }
        try {
            if (patchJson != null) {
                Path instanceRoot = resolveInstanceRoot(patchJson);
                if (instanceRoot != null) {
                    Path cfg = instanceRoot.resolve("instance.cfg");
                    if (Files.isRegularFile(cfg)) {
                        updateInstanceCfgJavaPath(cfg, javaPath);
                        return;
                    }
                }
            }
            // TLauncher / Official launcher: persist the path in karma-jdk/java-path.txt
            // instead of rewriting versions/<ver>/<ver>.json, which could break launching.
            LOGGER.info("Saved Karma JDK path for standard/TLauncher: {}", javaPath);
        } catch (Exception e) {
            LOGGER.warn("Could not configure launcher Java path: {}", e.getMessage());
        }
    }

    private static void updateInstanceCfgJavaPath(Path cfg, String javaPath) throws IOException {
        String text = Files.readString(cfg, StandardCharsets.UTF_8);
        String newline = text.contains("\r\n") ? "\r\n" : "\n";
        boolean endsWithNewline = text.endsWith("\n");
        String[] raw = text.split("\r?\n", -1);
        int lineCount = raw.length;
        if (endsWithNewline && lineCount > 0 && raw[lineCount - 1].isEmpty()) {
            lineCount--;
        }
        List<String> lines = new ArrayList<>(lineCount + 3);
        for (int i = 0; i < lineCount; i++) lines.add(raw[i]);

        int javaPathIdx = -1;
        int overrideIdx = -1;
        int automaticIdx = -1;
        String currentPath = null;
        boolean overrideJavaLocation = false;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.startsWith("JavaPath=")) {
                currentPath = line.substring("JavaPath=".length()).trim();
                javaPathIdx = i;
            } else if (line.startsWith("OverrideJavaLocation=")) {
                overrideJavaLocation = Boolean.parseBoolean(line.substring("OverrideJavaLocation=".length()).trim());
                overrideIdx = i;
            } else if (line.startsWith("AutomaticJava=")) {
                automaticIdx = i;
            }
        }
        boolean shouldSet = !overrideJavaLocation
                || currentPath == null
                || currentPath.isEmpty()
                || !isExistingFile(currentPath)
                || isKarmaOrDefaultJavaPath(currentPath);
        if (!shouldSet) {
            LOGGER.info("Keeping user-configured Java path in {}: {}", cfg.getFileName(), currentPath);
            return;
        }
        if (javaPathIdx >= 0) {
            lines.set(javaPathIdx, "JavaPath=" + javaPath);
        } else {
            int insertAt = lines.size();
            for (int i = 1; i < lines.size(); i++) {
                if (lines.get(i).startsWith("[")) {
                    insertAt = i;
                    break;
                }
            }
            lines.add(insertAt, "JavaPath=" + javaPath);
            if (overrideIdx >= insertAt) overrideIdx++;
            if (automaticIdx >= insertAt) automaticIdx++;
            javaPathIdx = insertAt;
        }
        if (overrideIdx >= 0) {
            lines.set(overrideIdx, "OverrideJavaLocation=true");
        } else {
            lines.add(javaPathIdx + 1, "OverrideJavaLocation=true");
            if (automaticIdx > javaPathIdx) automaticIdx++;
        }
        if (automaticIdx >= 0) {
            lines.set(automaticIdx, "AutomaticJava=false");
        }
        StringBuilder out = new StringBuilder(text.length() + 128);
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) out.append(newline);
            out.append(lines.get(i));
        }
        if (endsWithNewline) out.append(newline);
        String updated = out.toString();
        if (updated.equals(text)) return;
        Path tmp = Files.createTempFile(cfg.getParent(), "karma-instance-", ".tmp");
        try {
            Files.writeString(tmp, updated, StandardCharsets.UTF_8);
            Files.move(tmp, cfg, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
        LOGGER.info("Configured Karma JDK in {}: JavaPath={}", cfg.getFileName(), javaPath);
    }

    private static boolean isExistingFile(String path) {
        try {
            return Files.isRegularFile(Path.of(path));
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isKarmaOrDefaultJavaPath(String path) {
        String norm = path.replace('\\', '/').toLowerCase(Locale.ROOT);
        if (norm.contains("karma-jdk")) return true;
        if (norm.contains("/java-runtime-") || norm.contains("/java-runtime/")) return true;
        return norm.contains("/halkylauncher/java/") || norm.contains("/prismlauncher/java/")
                || norm.contains("/multimc/java/") || norm.contains("/polymc/java/");
    }

    private static void writeJavaPathMarker(Path gameDir, String javaPath) throws IOException {
        Path jdkRoot = gameDir.resolve("karma-jdk");
        Files.createDirectories(jdkRoot);
        Path marker = jdkRoot.resolve("java-path.txt");
        if (Files.isRegularFile(marker)) {
            try {
                if (Files.readString(marker, StandardCharsets.UTF_8).trim().equals(javaPath)) return;
            } catch (IOException ignored) {}
        }
        Path tmp = Files.createTempFile(jdkRoot, "java-path-", ".tmp");
        try {
            Files.writeString(tmp, javaPath + "\n", StandardCharsets.UTF_8);
            Files.move(tmp, marker, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static boolean isVersionAtLeast(String version, String minimum) {
        if (version == null || version.isBlank()) return false;
        int[] v = parseVersion(version);
        int[] m = parseVersion(minimum);
        int n = Math.max(v.length, m.length);
        for (int i = 0; i < n; i++) {
            int a = i < v.length ? v[i] : 0;
            int b = i < m.length ? m[i] : 0;
            if (a != b) return a > b;
        }
        return true;
    }

    private static int[] parseVersion(String version) {
        String[] raw = version.trim().split("[^0-9]+");
        int[] out = new int[raw.length];
        int n = 0;
        for (String s : raw) {
            if (s.isEmpty()) continue;
            try { out[n++] = Integer.parseInt(s); } catch (NumberFormatException ignored) {}
        }
        if (n == out.length) return out;
        int[] trimmed = new int[n];
        System.arraycopy(out, 0, trimmed, 0, n);
        return trimmed;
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
                DialogHandle dialog = showDownloadDialog("Karma NeoForge", "Скачиваю библиотеки...");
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

    private static final class DialogHandle {
        final AtomicBoolean closed = new AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicReference<JDialog> dialog = new java.util.concurrent.atomic.AtomicReference<>();
    }

    private static DialogHandle showDownloadDialog(String title, String message) {
        if (GraphicsEnvironment.isHeadless()) return null;
        DialogHandle handle = new DialogHandle();
        try {
            SwingUtilities.invokeLater(() -> {
                if (handle.closed.get()) return;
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
                handle.dialog.set(d);
                if (handle.closed.get()) {
                    d.dispose();
                    return;
                }
                d.setVisible(true);
            });
            return handle;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static void closeDialog(DialogHandle handle) {
        if (handle == null) return;
        handle.closed.set(true);
        SwingUtilities.invokeLater(() -> {
            JDialog d = handle.dialog.getAndSet(null);
            if (d != null) d.dispose();
        });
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
            Path parent = file.getParent();
            Path tmp = Files.createTempFile(parent != null ? parent : Path.of("."), "karma-cfg-", ".tmp");
            try {
                Files.writeString(tmp, text.replace(from, to), StandardCharsets.UTF_8);
                try {
                    Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
            LOGGER.info("Karma default updated in {}: {} -> {}", file.getFileName(), from, to);
        }
    }
}
