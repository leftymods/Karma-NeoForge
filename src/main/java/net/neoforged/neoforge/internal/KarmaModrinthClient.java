package net.neoforged.neoforge.internal;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Lightweight HTTPS Modrinth API v2 client for searching, resolving, and downloading verified NeoForge 1.21.1 mods.
 */
public final class KarmaModrinthClient {
    private static final String API = "https://api.modrinth.com/v2";
    private static final String USER_AGENT = "Karma-NeoForge/21.1.307 (https://github.com/leftymods/Karma-NeoForge)";
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(12))
            .build();

    public record SearchHit(
            String projectId,
            String slug,
            String title,
            String description,
            long downloads,
            String clientSide,
            String serverSide
    ) {}

    private KarmaModrinthClient() {}

    public static List<SearchHit> search(String query, int limit) throws IOException, InterruptedException {
        String q = URLEncoder.encode(query == null ? "" : query.trim(), StandardCharsets.UTF_8);
        String facets = URLEncoder.encode("[[\"categories:neoforge\"],[\"versions:1.21.1\"],[\"project_type:mod\"]]", StandardCharsets.UTF_8);
        String url = API + "/search?query=" + q + "&facets=" + facets + "&limit=" + Math.max(1, Math.min(25, limit));
        JsonObject root = getJson(url).getAsJsonObject();
        List<SearchHit> out = new ArrayList<>();
        if (root.has("hits") && root.get("hits").isJsonArray()) {
            for (JsonElement el : root.getAsJsonArray("hits")) {
                if (!el.isJsonObject()) continue;
                JsonObject h = el.getAsJsonObject();
                out.add(new SearchHit(
                        str(h, "project_id"),
                        str(h, "slug"),
                        str(h, "title"),
                        str(h, "description"),
                        h.has("downloads") ? h.get("downloads").getAsLong() : 0L,
                        str(h, "client_side"),
                        str(h, "server_side")
                ));
            }
        }
        return out;
    }

    public static KarmaModManifest.ModEntry resolveLatest(String projectId, String displayName, boolean clientRequired)
            throws IOException, InterruptedException {
        String loaders = URLEncoder.encode("[\"neoforge\"]", StandardCharsets.UTF_8);
        String versions = URLEncoder.encode("[\"1.21.1\"]", StandardCharsets.UTF_8);
        String url = API + "/project/" + URLEncoder.encode(projectId, StandardCharsets.UTF_8)
                + "/version?loaders=" + loaders + "&game_versions=" + versions;
        JsonArray arr = getJson(url).getAsJsonArray();
        if (arr.isEmpty()) {
            throw new IOException("Нет версии для NeoForge 1.21.1");
        }
        JsonObject ver = arr.get(0).getAsJsonObject();
        JsonArray files = ver.getAsJsonArray("files");
        if (files == null || files.isEmpty()) {
            throw new IOException("У версии нет файлов");
        }
        JsonObject chosen = files.get(0).getAsJsonObject();
        for (JsonElement el : files) {
            JsonObject f = el.getAsJsonObject();
            if (f.has("primary") && f.get("primary").getAsBoolean()) {
                chosen = f;
                break;
            }
        }
        String fileName = str(chosen, "filename");
        String downloadUrl = str(chosen, "url");
        if (!KarmaModManifest.isSafeJarName(fileName) || !isAllowedDownloadUrl(downloadUrl)) {
            throw new IOException("Недопустимый файл или URL: " + fileName);
        }
        long size = chosen.has("size") ? chosen.get("size").getAsLong() : 0L;
        String sha512 = "";
        if (chosen.has("hashes") && chosen.get("hashes").isJsonObject()) {
            sha512 = str(chosen.getAsJsonObject("hashes"), "sha512");
        }
        String versionNum = str(ver, "version_number");
        String versionId = str(ver, "id");
        String title = (displayName == null || displayName.isBlank()) ? fileName : displayName;
        return new KarmaModManifest.ModEntry(
                projectId, title, fileName, versionNum, sha512, size,
                downloadUrl, projectId, versionId, true, clientRequired
        );
    }

    public static void downloadVerified(KarmaModManifest.ModEntry entry, Path modsDir) throws Exception {
        if (!KarmaModManifest.isSafeJarName(entry.fileName())) {
            throw new IOException("Небезопасное имя файла: " + entry.fileName());
        }
        if (!isAllowedDownloadUrl(entry.downloadUrl())) {
            throw new IOException("Неразрешённый источник загрузки: " + entry.downloadUrl());
        }
        Files.createDirectories(modsDir);
        Path target = modsDir.resolve(entry.fileName());
        Path backupDir = modsDir.resolve(".karma-backup");
        Path tmp = Files.createTempFile(modsDir, "karma-mod-", ".tmp");
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(entry.downloadUrl()))
                    .timeout(Duration.ofMinutes(2))
                    .header("User-Agent", USER_AGENT)
                    .GET()
                    .build();
            HttpResponse<Path> resp = sendWithRetry(req, HttpResponse.BodyHandlers.ofFile(tmp));
            if (resp.statusCode() != 200) {
                throw new IOException("HTTP " + resp.statusCode());
            }
            if (entry.size() > 0 && Files.size(tmp) != entry.size()) {
                throw new IOException("Несовпадение размера файла");
            }
            if (entry.sha512() != null && !entry.sha512().isBlank()) {
                String actual = KarmaModManifest.sha512(tmp);
                if (!entry.sha512().equalsIgnoreCase(actual)) {
                    throw new IOException("Несовпадение SHA-512");
                }
            }
            if (Files.isRegularFile(target)) {
                Files.createDirectories(backupDir);
                Files.copy(target, backupDir.resolve(entry.fileName()), StandardCopyOption.REPLACE_EXISTING);
            }
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            // If a disabled copy existed, remove it so the new enabled copy takes over cleanly
            Files.deleteIfExists(modsDir.resolve(entry.fileName() + ".disabled"));
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    public static boolean isAllowedDownloadUrl(String url) {
        if (url == null || url.isBlank()) return false;
        try {
            URI uri = URI.create(url);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            return "https".equals(scheme) && ("cdn.modrinth.com".equals(host) || host.endsWith(".modrinth.com"));
        } catch (Exception e) {
            return false;
        }
    }

    private static JsonElement getJson(String url) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .GET()
                .build();
        HttpResponse<String> resp = sendWithRetry(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new IOException("Modrinth HTTP " + resp.statusCode());
        }
        return JsonParser.parseString(resp.body());
    }

    private static <T> HttpResponse<T> sendWithRetry(HttpRequest req, HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        IOException last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                return HTTP.send(req, handler);
            } catch (IOException e) {
                last = e;
                if (attempt < 3) {
                    Thread.sleep(400L * attempt);
                }
            }
        }
        throw last;
    }

    private static String str(JsonObject obj, String key) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsString() : "";
    }
}
