package net.neoforged.neoforge.internal;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Authoritative modpack manifest synced between Karma NeoForge server and clients.
 * Stored as karma-modpack.json in the server game directory.
 */
public final class KarmaModManifest {
    private static final Logger LOGGER = LoggerFactory.getLogger(KarmaModManifest.class);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    public static final String FILE_NAME = "karma-modpack.json";

    public record ModEntry(
            String modId,
            String name,
            String fileName,
            String version,
            String sha512,
            long size,
            String downloadUrl,
            String projectId,
            String versionId,
            boolean enabled,
            boolean clientRequired
    ) {}

    public record Diff(
            List<ModEntry> toDownload,
            List<ModEntry> toEnable,
            List<String> toDisable
    ) {
        public boolean isEmpty() {
            return toDownload.isEmpty() && toEnable.isEmpty() && toDisable.isEmpty();
        }
    }

    public int formatVersion = 1;
    public String mcVersion = "1.21.1";
    public String loader = "neoforge";
    public long updatedAt = System.currentTimeMillis();
    public List<ModEntry> mods = new ArrayList<>();

    public String toJson() {
        return GSON.toJson(this);
    }

    public static KarmaModManifest fromJson(String json) {
        if (json == null || json.isBlank()) return new KarmaModManifest();
        KarmaModManifest m = GSON.fromJson(json, KarmaModManifest.class);
        if (m == null) return new KarmaModManifest();
        if (m.mods == null) m.mods = new ArrayList<>();
        return m;
    }

    public static KarmaModManifest load(Path gameDir) {
        Path file = gameDir.resolve(FILE_NAME);
        if (Files.isRegularFile(file)) {
            try {
                return fromJson(Files.readString(file, StandardCharsets.UTF_8));
            } catch (Exception e) {
                LOGGER.warn("Failed to read {}: {}", file, e.getMessage());
            }
        }
        return new KarmaModManifest();
    }

    public void save(Path gameDir) throws IOException {
        this.updatedAt = System.currentTimeMillis();
        Files.createDirectories(gameDir);
        Path target = gameDir.resolve(FILE_NAME);
        Path tmp = Files.createTempFile(gameDir, "karma-manifest-", ".tmp");
        try {
            Files.writeString(tmp, toJson(), StandardCharsets.UTF_8);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    public ModEntry findByFile(String fileName) {
        if (fileName == null) return null;
        for (ModEntry entry : mods) {
            if (fileName.equalsIgnoreCase(entry.fileName())) return entry;
        }
        return null;
    }

    public void upsert(ModEntry entry) {
        for (int i = 0; i < mods.size(); i++) {
            ModEntry cur = mods.get(i);
            boolean sameProject = entry.projectId() != null && !entry.projectId().isBlank()
                    && entry.projectId().equals(cur.projectId());
            if (sameProject || cur.fileName().equalsIgnoreCase(entry.fileName())) {
                mods.set(i, entry);
                return;
            }
        }
        mods.add(entry);
        mods.sort(Comparator.comparing(ModEntry::name, String.CASE_INSENSITIVE_ORDER));
    }

    public boolean removeByFile(String fileName) {
        return mods.removeIf(e -> e.fileName().equalsIgnoreCase(fileName));
    }

    public static boolean isSafeJarName(String name) {
        if (name == null || name.isBlank()) return false;
        if (name.contains("/") || name.contains("\\") || name.contains("..")) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".jar") && lower.length() > 4;
    }

    public static String sha512(Path file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-512");
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) != -1;) {
                md.update(buf, 0, n);
            }
        }
        StringBuilder sb = new StringBuilder(128);
        for (byte b : md.digest()) {
            sb.append(String.format("%02x", b & 255));
        }
        return sb.toString();
    }

    /**
     * Computes which mods the local client needs to download, enable, or disable to match the server manifest.
     */
    public static Diff computeDiff(KarmaModManifest server, Path localModsDir) {
        List<ModEntry> toDownload = new ArrayList<>();
        List<ModEntry> toEnable = new ArrayList<>();
        List<String> toDisable = new ArrayList<>();

        Map<String, Path> activeLocal = new LinkedHashMap<>();
        Map<String, Path> disabledLocal = new LinkedHashMap<>();
        if (Files.isDirectory(localModsDir)) {
            try (var stream = Files.list(localModsDir)) {
                stream.filter(Files::isRegularFile).forEach(p -> {
                    String n = p.getFileName().toString();
                    if (n.endsWith(".jar")) {
                        activeLocal.put(n.toLowerCase(Locale.ROOT), p);
                    } else if (n.endsWith(".jar.disabled")) {
                        String base = n.substring(0, n.length() - ".disabled".length());
                        disabledLocal.put(base.toLowerCase(Locale.ROOT), p);
                    }
                });
            } catch (IOException ignored) {}
        }

        for (ModEntry entry : server.mods) {
            if (!isSafeJarName(entry.fileName())) continue;
            String key = entry.fileName().toLowerCase(Locale.ROOT);
            if (!entry.enabled()) {
                if (activeLocal.containsKey(key)) {
                    toDisable.add(entry.fileName());
                }
                continue;
            }
            if (!entry.clientRequired()) continue;

            Path active = activeLocal.get(key);
            if (active != null) {
                if (entry.sha512() != null && !entry.sha512().isBlank()) {
                    try {
                        if (entry.sha512().equalsIgnoreCase(sha512(active))) {
                            continue;
                        }
                    } catch (Exception ignored) {}
                    if (entry.downloadUrl() != null && !entry.downloadUrl().isBlank()) {
                        toDownload.add(entry);
                    }
                }
                continue;
            }
            Path disabled = disabledLocal.get(key);
            if (disabled != null) {
                toEnable.add(entry);
                continue;
            }
            if (entry.downloadUrl() != null && !entry.downloadUrl().isBlank()) {
                toDownload.add(entry);
            }
        }
        return new Diff(toDownload, toEnable, toDisable);
    }

    /**
     * Merges disk files in modsDir into the manifest so existing installed mods also appear in the admin panel.
     */
    public void syncFromDisk(Path modsDir) {
        if (!Files.isDirectory(modsDir)) return;
        try (var stream = Files.list(modsDir)) {
            stream.filter(Files::isRegularFile).forEach(p -> {
                String n = p.getFileName().toString();
                boolean enabled = n.endsWith(".jar");
                boolean disabled = n.endsWith(".jar.disabled");
                if (!enabled && !disabled) return;
                String baseName = enabled ? n : n.substring(0, n.length() - ".disabled".length());
                if (!isSafeJarName(baseName)) return;
                ModEntry existing = findByFile(baseName);
                if (existing != null) {
                    if (existing.enabled() != enabled) {
                        upsert(new ModEntry(
                                existing.modId(), existing.name(), existing.fileName(),
                                existing.version(), existing.sha512(), existing.size(),
                                existing.downloadUrl(), existing.projectId(), existing.versionId(),
                                enabled, existing.clientRequired()));
                    }
                    return;
                }
                try {
                    String nice = baseName.substring(0, baseName.length() - 4);
                    mods.add(new ModEntry(
                            nice.toLowerCase(Locale.ROOT), nice, baseName,
                            "", "", Files.size(p), "", "", "", enabled, true));
                } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
        mods.sort(Comparator.comparing(ModEntry::name, String.CASE_INSENSITIVE_ORDER));
    }
}
