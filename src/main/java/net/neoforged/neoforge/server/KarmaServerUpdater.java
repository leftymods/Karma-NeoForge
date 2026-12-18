/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.logging.LogUtils;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import net.minecraft.server.MinecraftServer;
import net.neoforged.fml.loading.FMLLoader;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

/** Server-only OTA: downloads update and schedules jar replacement on next launch. */
public final class KarmaServerUpdater {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final String DEFAULT_URL = "https://api.github.com/repos/leftymods/Karma-NeoForge/releases/latest";
    private static volatile boolean started;

    private KarmaServerUpdater() {}

    public static void start(MinecraftServer server) {
        if (started) return;
        started = true;
        String url = System.getProperty("karma.updateUrl", DEFAULT_URL);
        if (url.isBlank() || "off".equalsIgnoreCase(url) || "false".equalsIgnoreCase(url)) return;
        Path serverDir = server.getServerDirectory();
        CompletableFuture.runAsync(() -> checkAndSchedule(url, serverDir));
    }

    private static void checkAndSchedule(String url, Path serverDir) {
        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NORMAL).build();
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "Karma-NeoForge-ServerUpdater")
                    .GET().build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) return;
            JsonObject json = JsonParser.parseString(resp.body()).getAsJsonObject();
            String tag = str(json, "tag_name");
            if (tag == null || tag.isBlank()) tag = str(json, "name");
            if (tag == null) return;
            String latest = normalize(tag);
            String current = normalize(currentVersion());
            if (latest.isEmpty() || latest.equals(current) || !isNewer(latest, current)) return;

            Asset asset = pickAsset(json);
            if (asset == null) {
                LOGGER.info("Karma update {} found, but no installer/universal asset in release.", tag);
                return;
            }

            Path updates = serverDir.resolve("karma-updates");
            Files.createDirectories(updates);
            Path staged = updates.resolve(asset.name);
            download(client, asset.url, staged);

            List<Path> targets = findTargets(serverDir, currentVersion());
            if (targets.isEmpty()) {
                LOGGER.warn("Karma update {} downloaded to {}, but no installed NeoForge jars were found to replace on next launch.", tag, staged.toAbsolutePath());
                return;
            }
            writeApplyScript(serverDir, staged, targets);
            LOGGER.info("Karma update {} downloaded (current {}). Will replace {} jar(s) on next server launch. Staged: {}", tag, currentVersion(), targets.size(), staged.toAbsolutePath());
        } catch (Exception e) {
            LOGGER.debug("Karma server update check skipped: {}", e.toString());
        }
    }

    private static void download(HttpClient client, String url, Path out) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMinutes(2))
                .header("Accept", "application/octet-stream")
                .header("User-Agent", "Karma-NeoForge-ServerUpdater")
                .GET().build();
        HttpResponse<InputStream> resp = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) throw new IllegalStateException("HTTP " + resp.statusCode());
        try (InputStream in = resp.body()) {
            Files.copy(in, out, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    @Nullable
    private static Asset pickAsset(JsonObject json) {
        if (!json.has("assets") || !json.get("assets").isJsonArray()) return null;
        JsonArray assets = json.getAsJsonArray("assets");
        Asset installer = null;
        Asset universal = null;
        for (JsonElement el : assets) {
            if (!el.isJsonObject()) continue;
            JsonObject a = el.getAsJsonObject();
            String name = str(a, "name");
            String dl = str(a, "browser_download_url");
            if (name == null || dl == null) continue;
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.endsWith("-installer.jar")) installer = new Asset(name, dl);
            else if (lower.endsWith("-universal.jar")) universal = new Asset(name, dl);
        }
        return installer != null ? installer : universal;
    }

    private static List<Path> findTargets(Path serverDir, String currentVersion) {
        List<Path> out = new ArrayList<>();
        String v = normalize(currentVersion);
        try {
            Path libs = serverDir.resolve("libraries").resolve("net").resolve("neoforged").resolve("neoforge");
            if (Files.isDirectory(libs)) {
                try (var stream = Files.walk(libs, 3)) {
                    stream.filter(Files::isRegularFile).forEach(p -> {
                        String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
                        boolean isJar = name.endsWith("-installer.jar") || name.endsWith("-universal.jar");
                        boolean versionMatch = v.isEmpty() || p.toString().contains(v);
                        if (isJar && versionMatch) out.add(p.toAbsolutePath().normalize());
                    });
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    private static void writeApplyScript(Path serverDir, Path staged, List<Path> targets) throws Exception {
        Path sh = serverDir.resolve("apply-karma-update.sh");
        StringBuilder bash = new StringBuilder();
        bash.append("#!/usr/bin/env sh\nset -eu\n");
        bash.append("PID=").append(ProcessHandle.current().pid()).append("\n");
        bash.append("STAGED='").append(escSh(staged.toAbsolutePath().toString())).append("'\n");
        bash.append("while kill -0 \"$PID\" 2>/dev/null; do sleep 1; done\n");
        for (Path t : targets) {
            bash.append("cp -f \"$STAGED\" '").append(escSh(t.toString())).append("'\n");
        }
        bash.append("echo 'Karma update applied.'\n");
        Files.writeString(sh, bash.toString());
        try {
            sh.toFile().setExecutable(true);
        } catch (Throwable ignored) {}

        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        if (windows) {
            Path ps1 = serverDir.resolve("apply-karma-update.ps1");
            StringBuilder sb = new StringBuilder();
            sb.append("$ErrorActionPreference='Stop'\n");
            sb.append("$pidToWait=").append(ProcessHandle.current().pid()).append("\n");
            sb.append("$staged='").append(esc(staged.toAbsolutePath().toString())).append("'\n");
            sb.append("try { Wait-Process -Id $pidToWait -ErrorAction SilentlyContinue } catch {}\n");
            for (Path t : targets) {
                sb.append("Copy-Item -LiteralPath $staged -Destination '").append(esc(t.toString())).append("' -Force\n");
            }
            sb.append("Write-Host 'Karma update applied.'\n");
            Files.writeString(ps1, sb.toString());
            Path cmd = serverDir.resolve("apply-karma-update.cmd");
            Files.writeString(cmd, "@echo off\r\npowershell -NoProfile -ExecutionPolicy Bypass -File \"%~dp0apply-karma-update.ps1\"\r\n");
            new ProcessBuilder("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", ps1.toAbsolutePath().toString())
                    .directory(serverDir.toFile())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
        } else {
            // Linux/Arch/Docker: use sh; works in minimal containers with /bin/sh.
            new ProcessBuilder("sh", sh.toAbsolutePath().toString())
                    .directory(serverDir.toFile())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
        }
    }

    private static String esc(String s) {
        return s.replace("'", "''");
    }

    private static String escSh(String s) {
        return s.replace("'", "'\"'\"'");
    }

    private static String currentVersion() {
        try {
            String v = FMLLoader.versionInfo().neoForgeVersion();
            return v == null ? "" : v;
        } catch (Throwable t) {
            return "";
        }
    }

    @Nullable
    private static String str(JsonObject json, String key) {
        return json.has(key) && !json.get(key).isJsonNull() ? json.get(key).getAsString() : null;
    }

    private static String normalize(String v) {
        if (v == null) return "";
        v = v.trim();
        if (v.startsWith("v") || v.startsWith("V")) v = v.substring(1);
        int plus = v.indexOf('+');
        if (plus >= 0) v = v.substring(0, plus);
        return v;
    }

    private static boolean isNewer(String latest, String current) {
        int[] l = parts(latest);
        int[] c = parts(current);
        int n = Math.max(l.length, c.length);
        for (int i = 0; i < n; i++) {
            int lv = i < l.length ? l[i] : 0;
            int cv = i < c.length ? c[i] : 0;
            if (lv != cv) return lv > cv;
        }
        return false;
    }

    private static int[] parts(String v) {
        String[] raw = v.split("[^0-9]+");
        int[] out = new int[raw.length];
        int n = 0;
        for (String s : raw) {
            if (s.isEmpty()) continue;
            try {
                out[n++] = Integer.parseInt(s);
            } catch (NumberFormatException ignored) {}
        }
        if (n == out.length) return out;
        int[] trimmed = new int[n];
        System.arraycopy(out, 0, trimmed, 0, n);
        return trimmed;
    }

    private record Asset(String name, String url) {}
}
