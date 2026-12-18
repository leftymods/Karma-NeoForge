/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.client;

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
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import net.neoforged.fml.loading.FMLLoader;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

/** Lightweight OTA update check + client auto-install (applies on next launch). */
public final class KarmaUpdateChecker {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final String DEFAULT_URL = "https://api.github.com/repos/leftymods/Karma-NeoForge/releases/latest";
    private static final AtomicReference<Result> RESULT = new AtomicReference<>(Result.NONE);
    private static volatile boolean started;
    private static volatile boolean applying;

    private KarmaUpdateChecker() {}

    public static void start() {
        if (started) return;
        started = true;
        String url = System.getProperty("karma.updateUrl", DEFAULT_URL);
        if (url.isBlank() || "off".equalsIgnoreCase(url) || "false".equalsIgnoreCase(url)) return;
        CompletableFuture.runAsync(() -> check(url));
    }

    public static Result result() {
        return RESULT.get();
    }

    public static void downloadAndApply(Path gameDir) {
        Result r = RESULT.get();
        if (!r.available() || r.installerUrl() == null && r.universalUrl() == null) return;
        if (applying) return;
        applying = true;
        RESULT.set(r.withStatus(Status.DOWNLOADING, "Скачивание..."));
        CompletableFuture.runAsync(() -> {
            try {
                HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NORMAL).build();
                Path updates = gameDir.resolve("karma-updates");
                Files.createDirectories(updates);
                Path instFile = null;
                Path uniFile = null;
                if (r.installerUrl() != null && r.installerName() != null) {
                    instFile = updates.resolve(r.installerName());
                    download(client, r.installerUrl(), instFile);
                }
                if (r.universalUrl() != null && r.universalName() != null) {
                    uniFile = updates.resolve(r.universalName());
                    download(client, r.universalUrl(), uniFile);
                }
                List<Path> instTargets = findTargets(gameDir, "installer.jar");
                List<Path> uniTargets = findTargets(gameDir, "universal.jar");
                if (instTargets.isEmpty() && uniTargets.isEmpty()) {
                    RESULT.set(r.withStatus(Status.FAILED, "Не удалось найти jar для замены"));
                    return;
                }
                Path patchJson = findPatchJson(gameDir);
                writeApplyScript(gameDir, instFile, uniFile, instTargets, uniTargets, patchJson, r.latest());
                RESULT.set(r.withStatus(Status.READY, "Готово: перезапустите игру"));
                LOGGER.info("Karma update {} downloaded; scheduled apply on exit (installer targets={}, universal targets={})", r.latest(), instTargets.size(), uniTargets.size());
            } catch (Exception e) {
                LOGGER.warn("Karma update download failed: {}", e.toString());
                RESULT.set(r.withStatus(Status.FAILED, "Ошибка обновления"));
                applying = false;
            }
        });
    }

    private static void check(String url) {
        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NORMAL).build();
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(8))
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "Karma-NeoForge-UpdateChecker")
                    .GET().build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) return;
            JsonObject json = JsonParser.parseString(resp.body()).getAsJsonObject();
            String tag = getString(json, "tag_name");
            if (tag == null || tag.isBlank()) tag = getString(json, "name");
            String html = getString(json, "html_url");
            if (tag == null) return;
            String latest = normalize(tag);
            String current = normalize(currentVersion());
            if (!latest.isEmpty() && !latest.equals(current) && isNewer(latest, current)) {
                Asset inst = pickAsset(json, "-installer.jar");
                Asset uni = pickAsset(json, "-universal.jar");
                RESULT.set(new Result(true, tag, html != null ? html : "https://github.com/leftymods/Karma-NeoForge/releases",
                        inst != null ? inst.name : null, inst != null ? inst.url : null,
                        uni != null ? uni.name : null, uni != null ? uni.url : null,
                        Status.AVAILABLE, null));
                LOGGER.info("Karma update available: {} (current {})", tag, currentVersion());
            }
        } catch (Exception e) {
            LOGGER.debug("Karma update check skipped: {}", e.toString());
        }
    }

    private static void download(HttpClient client, String url, Path out) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMinutes(3))
                .header("Accept", "application/octet-stream")
                .header("User-Agent", "Karma-NeoForge-UpdateChecker")
                .GET().build();
        HttpResponse<InputStream> resp = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) throw new IllegalStateException("HTTP " + resp.statusCode());
        try (InputStream in = resp.body()) {
            Files.copy(in, out, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static List<Path> findTargets(Path gameDir, String suffix) {
        List<Path> out = new ArrayList<>();
        String v = normalize(currentVersion());
        List<Path> roots = new ArrayList<>();
        roots.add(gameDir.resolve("libraries").resolve("net").resolve("neoforged").resolve("neoforge"));
        Path parent = gameDir.getParent();
        if (parent != null) {
            roots.add(parent.resolve("libraries").resolve("net").resolve("neoforged").resolve("neoforge"));
            roots.add(parent.resolve("custom-libraries").resolve("net").resolve("neoforged").resolve("neoforge"));
        }
        Path gdParent = gameDir.toAbsolutePath().normalize().getParent();
        // common Prism/Halky: gameDir is instance/minecraft, libraries are under launcher root
        Path cursor = gameDir.toAbsolutePath().normalize();
        for (int i = 0; i < 4 && cursor != null; i++) {
            roots.add(cursor.resolve("libraries").resolve("net").resolve("neoforged").resolve("neoforge"));
            roots.add(cursor.resolve("custom-libraries").resolve("net").resolve("neoforged").resolve("neoforge"));
            cursor = cursor.getParent();
        }
        for (Path libs : roots) {
            try {
                if (!Files.isDirectory(libs)) continue;
                try (var stream = Files.walk(libs, 4)) {
                    stream.filter(Files::isRegularFile).forEach(p -> {
                        String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
                        boolean isJar = name.endsWith(suffix);
                        boolean versionMatch = v.isEmpty() || p.toString().contains(v);
                        if (isJar && versionMatch) {
                            Path n = p.toAbsolutePath().normalize();
                            if (!out.contains(n)) out.add(n);
                        }
                    });
                }
            } catch (Exception ignored) {}
        }
        return out;
    }

    @Nullable
    private static Path findPatchJson(Path gameDir) {
        Path cursor = gameDir.toAbsolutePath().normalize();
        for (int i = 0; i < 5 && cursor != null; i++) {
            Path p = cursor.resolve("patches").resolve("net.neoforged.json");
            if (Files.isRegularFile(p)) return p;
            // instance root case: gameDir is .../instances/<id>/minecraft
            Path p2 = cursor.resolve("minecraft").resolve("..").normalize().resolve("patches").resolve("net.neoforged.json");
            if (Files.isRegularFile(p2)) return p2;
            cursor = cursor.getParent();
        }
        return null;
    }

    private static void writeApplyScript(Path gameDir, @Nullable Path instFile, @Nullable Path uniFile,
            List<Path> instTargets, List<Path> uniTargets, @Nullable Path patchJson, @Nullable String latestTag) throws Exception {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        String newVer = normalize(latestTag == null ? "" : latestTag);
        if (windows) {
            Path ps1 = gameDir.resolve("apply-karma-update.ps1");
            StringBuilder sb = new StringBuilder();
            sb.append("$ErrorActionPreference='Stop'\n");
            sb.append("$pidToWait=").append(ProcessHandle.current().pid()).append("\n");
            sb.append("try { Wait-Process -Id $pidToWait -ErrorAction SilentlyContinue } catch {}\n");
            sb.append("Start-Sleep -Milliseconds 500\n");
            if (instFile != null) {
                sb.append("$inst='").append(esc(instFile.toAbsolutePath().toString())).append("'\n");
                for (Path t : instTargets) sb.append("Copy-Item -LiteralPath $inst -Destination '").append(esc(t.toString())).append("' -Force\n");
            }
            if (uniFile != null) {
                sb.append("$uni='").append(esc(uniFile.toAbsolutePath().toString())).append("'\n");
                for (Path t : uniTargets) sb.append("Copy-Item -LiteralPath $uni -Destination '").append(esc(t.toString())).append("' -Force\n");
            }
            if (patchJson != null) {
                sb.append("$patch='").append(esc(patchJson.toAbsolutePath().toString())).append("'\n");
                sb.append("if (Test-Path -LiteralPath $patch) {\n");
                sb.append("  try {\n");
                sb.append("    $j = Get-Content -LiteralPath $patch -Raw | ConvertFrom-Json\n");
                sb.append("    foreach($mf in $j.mavenFiles){\n");
                sb.append("      if($mf.downloads -and $mf.downloads.artifact){\n");
                sb.append("        $a=$mf.downloads.artifact; $src=$null\n");
                sb.append("        if($mf.name -like '*:neoforge:*:installer' -and $inst -and (Test-Path -LiteralPath $inst)){ $src=$inst }\n");
                sb.append("        if($mf.name -like '*:neoforge:*:universal' -and $uni -and (Test-Path -LiteralPath $uni)){ $src=$uni }\n");
                sb.append("        if($src){ $b=[IO.File]::ReadAllBytes($src); $a.sha1=([System.Security.Cryptography.SHA1]::Create().ComputeHash($b) | ForEach-Object { $_.ToString('x2') }) -join ''; $a.size=$b.Length }\n");
                sb.append("      }\n");
                sb.append("    }\n");
                sb.append("    $j | ConvertTo-Json -Depth 100 | Set-Content -LiteralPath $patch -Encoding UTF8\n");
                sb.append("  } catch {}\n");
                sb.append("}\n");
            }
            sb.append("# remove stale patched client cache so installer repatches\n");
            sb.append("$roots = @($env:APPDATA + '\\HalkyLauncher\\libraries\\net\\neoforged\\neoforge', $env:APPDATA + '\\PrismLauncher\\libraries\\net\\neoforged\\neoforge')\n");
            sb.append("foreach($r in $roots){ if(Test-Path -LiteralPath $r){ Get-ChildItem -LiteralPath $r -Recurse -Filter '*-client.jar' -ErrorAction SilentlyContinue | Remove-Item -Force -ErrorAction SilentlyContinue } }\n");
            sb.append("Write-Host 'Karma update applied.'\n");
            Files.writeString(ps1, sb.toString());
            Path cmd = gameDir.resolve("apply-karma-update.cmd");
            Files.writeString(cmd, "@echo off\r\npowershell -NoProfile -ExecutionPolicy Bypass -File \"%~dp0apply-karma-update.ps1\"\r\n");
            new ProcessBuilder("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", ps1.toAbsolutePath().toString())
                    .directory(gameDir.toFile())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
        } else {
            Path sh = gameDir.resolve("apply-karma-update.sh");
            StringBuilder bash = new StringBuilder();
            bash.append("#!/usr/bin/env sh\nset -eu\n");
            bash.append("PID=").append(ProcessHandle.current().pid()).append("\n");
            bash.append("while kill -0 \"$PID\" 2>/dev/null; do sleep 1; done\n");
            bash.append("sleep 1\n");
            if (instFile != null) for (Path t : instTargets) bash.append("cp -f '").append(escSh(instFile.toAbsolutePath().toString())).append("' '").append(escSh(t.toString())).append("'\n");
            if (uniFile != null) for (Path t : uniTargets) bash.append("cp -f '").append(escSh(uniFile.toAbsolutePath().toString())).append("' '").append(escSh(t.toString())).append("'\n");
            bash.append("echo 'Karma update applied.'\n");
            Files.writeString(sh, bash.toString());
            try { sh.toFile().setExecutable(true); } catch (Throwable ignored) {}
            new ProcessBuilder("sh", sh.toAbsolutePath().toString())
                    .directory(gameDir.toFile())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
        }
    }

    private static String esc(String s) { return s.replace("'", "''"); }
    private static String escSh(String s) { return s.replace("'", "'\"'\"'"); }

    private static String currentVersion() {
        try {
            String v = FMLLoader.versionInfo().neoForgeVersion();
            return v == null ? "" : v;
        } catch (Throwable t) {
            return "";
        }
    }

    @Nullable
    private static Asset pickAsset(JsonObject json, String suffix) {
        if (!json.has("assets") || !json.get("assets").isJsonArray()) return null;
        JsonArray assets = json.getAsJsonArray("assets");
        for (JsonElement el : assets) {
            if (!el.isJsonObject()) continue;
            JsonObject a = el.getAsJsonObject();
            String name = str(a, "name");
            String dl = str(a, "browser_download_url");
            if (name == null || dl == null) continue;
            if (name.toLowerCase(Locale.ROOT).endsWith(suffix)) return new Asset(name, dl);
        }
        return null;
    }

    @Nullable
    private static String str(JsonObject json, String key) {
        return json.has(key) && !json.get(key).isJsonNull() ? json.get(key).getAsString() : null;
    }

    @Nullable
    private static String getString(JsonObject json, String key) { return str(json, key); }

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
            try { out[n++] = Integer.parseInt(s); } catch (NumberFormatException ignored) {}
        }
        if (n == out.length) return out;
        int[] trimmed = new int[n];
        System.arraycopy(out, 0, trimmed, 0, n);
        return trimmed;
    }

    public enum Status { NONE, AVAILABLE, DOWNLOADING, READY, FAILED }

    public record Result(boolean available, @Nullable String latest, @Nullable String url,
            @Nullable String installerName, @Nullable String installerUrl,
            @Nullable String universalName, @Nullable String universalUrl,
            Status status, @Nullable String statusText) {
        static final Result NONE = new Result(false, null, null, null, null, null, null, Status.NONE, null);
        Result withStatus(Status s, @Nullable String text) {
            return new Result(available, latest, url, installerName, installerUrl, universalName, universalUrl, s, text);
        }
    }

    private record Asset(String name, String url) {}
}
