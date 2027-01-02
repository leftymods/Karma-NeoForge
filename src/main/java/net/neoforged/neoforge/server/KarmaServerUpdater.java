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
import net.neoforged.neoforge.internal.KarmaDownload;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import net.minecraft.server.MinecraftServer;
import net.neoforged.fml.loading.FMLLoader;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

/** Server-only OTA: downloads the new NeoForge installer and applies it for the next server launch. */
public final class KarmaServerUpdater {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final String DEFAULT_URL = "https://api.github.com/repos/leftymods/Karma-NeoForge/releases/latest";
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private static final java.util.concurrent.ExecutorService UPDATE_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "karma-server-updater");
                t.setDaemon(true);
                return t;
            });
    private static volatile boolean started;

    private KarmaServerUpdater() {}

    private static java.util.List<Path> launchFiles(Path root, String current) {
        Path libs = root.resolve("libraries");
        Path dir = libs.resolve("net/neoforged/neoforge").resolve(current);
        return java.util.List.of(
                root.resolve("run.bat"),
                root.resolve("run.sh"),
                dir.resolve("win_args.txt"),
                dir.resolve("unix_args.txt"),
                libs.resolve(KarmaDownload.EARLYDISPLAY_REL),
                libs.resolve(KarmaDownload.MODLAUNCHER_REL)
        );
    }

    static void watchStartup(MinecraftServer server) {
        Path root = server.getServerDirectory();
        String cur = normalize(currentVersion());
        try {
            Path previous = root.resolve("karma-updates/previous-version");
            if (!Files.isRegularFile(previous)) {
                net.neoforged.neoforge.internal.KarmaTrial.clearStalePendingIfFailed(root, cur);
                return;
            }
            String old = Files.readString(previous).trim();
            KarmaDownload.validateVersion(old);
            net.neoforged.neoforge.internal.KarmaTrial.watch(root, cur, launchFiles(root, old));
            if (!Files.exists(root.resolve("karma-updates/trial/pending"))) {
                Files.deleteIfExists(previous);
            }
        } catch (Exception e) {
            LOGGER.warn("Cannot arm Karma rollback", e);
        }
    }

    public static void start(MinecraftServer server) {
        net.neoforged.neoforge.internal.KarmaTrial.markReady();
        if (started) return;
        started = true;
        String url = System.getProperty("karma.updateUrl", DEFAULT_URL);
        if (url.isBlank() || "off".equalsIgnoreCase(url) || "false".equalsIgnoreCase(url)) return;
        Path serverDir = server.getServerDirectory().toAbsolutePath().normalize();
        CompletableFuture.runAsync(() -> checkAndInstall(url, serverDir), UPDATE_EXECUTOR);
    }

    static void confirmOnShutdown(MinecraftServer server) {
        Path root = server.getServerDirectory();
        net.neoforged.neoforge.internal.KarmaTrial.confirmOnShutdown(root, normalize(currentVersion()));
        try {
            Path pending = root.resolve("karma-updates/trial/pending");
            Path previous = root.resolve("karma-updates/previous-version");
            if (!Files.exists(pending) && Files.isRegularFile(previous)) {
                Files.deleteIfExists(previous);
            }
        } catch (Exception e) {
            LOGGER.debug("Karma server update could not clean stale previous-version marker: {}", e.toString());
        }
    }

    private static void checkAndInstall(String url, Path serverDir) {
        try {
            HttpClient client = HTTP_CLIENT;
            if (!"https".equalsIgnoreCase(URI.create(url).getScheme())) throw new IllegalArgumentException("HTTPS required");
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "Karma-NeoForge-ServerUpdater")
                    .GET().build();
            HttpResponse<String> resp = KarmaDownload.sendWithRetry(client, req, HttpResponse.BodyHandlers::ofString);
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) return;
            JsonObject json = JsonParser.parseString(resp.body()).getAsJsonObject();
            String tag = str(json, "tag_name");
            if (tag == null || tag.isBlank()) tag = str(json, "name");
            if (tag == null) return;
            String latest = normalize(tag);
            String current = normalize(currentVersion());
            KarmaDownload.validateVersion(latest);
            KarmaDownload.validateVersion(current);
            if (latest.isEmpty() || latest.equals(current) || !isNewer(latest, current)) return;

            Asset installer = pickAsset(json, "-installer.jar");
            if (installer == null) {
                LOGGER.info("Karma update {} found, but no installer asset in release.", tag);
                return;
            }
            Asset universal = pickAsset(json, "-universal.jar");

            Path currentDir = serverDir.resolve("libraries").resolve("net").resolve("neoforged").resolve("neoforge").resolve(current);
            if (!Files.isDirectory(currentDir)) {
                LOGGER.warn("Karma update {} downloaded, but no installed NeoForge layout was found at {}.", tag, currentDir);
                return;
            }

            Path updates = serverDir.resolve("karma-updates");
            Files.createDirectories(updates);
            Path failed = updates.resolve("trial/failed");
            if (Files.exists(failed) && latest.equals(Files.readString(failed).trim())) return;
            net.neoforged.neoforge.internal.KarmaTrial.clearStalePendingIfFailed(serverDir, current);
            if (Files.exists(updates.resolve("trial/pending"))) {
                LOGGER.warn("Karma server update {} skipped: trial already pending ({}).", tag, Files.readString(updates.resolve("trial/pending")).trim());
                return;
            }

            java.util.Map<String, KarmaDownload.ManifestAsset> manifest =
                    KarmaDownload.verifyReleaseManifestIfConfigured(client, json, updates, new java.util.concurrent.atomic.AtomicBoolean(false));
            Path stagedInstaller = updates.resolve(installer.name);
            KarmaDownload.fetch(client, json, installer.url, stagedInstaller, latest, currentDir.resolve("neoforge-" + current + "-installer.jar"), current,
                    (phase, label, fraction) -> {}, new java.util.concurrent.atomic.AtomicBoolean(false), manifest);
            Path stagedUniversal = null;
            if (universal != null) {
                stagedUniversal = updates.resolve(universal.name);
                KarmaDownload.fetch(client, json, universal.url, stagedUniversal, latest, currentDir.resolve("neoforge-" + current + "-universal.jar"), current,
                        (phase, label, fraction) -> {}, new java.util.concurrent.atomic.AtomicBoolean(false), manifest);
            }

            Path newDir = serverDir.resolve("libraries").resolve("net").resolve("neoforged").resolve("neoforge").resolve(latest);
            Files.createDirectories(newDir);
            if (stagedUniversal != null) {
                Path uniTmp = newDir.resolve("neoforge-" + latest + "-universal.jar.karma.tmp");
                Files.copy(stagedUniversal, uniTmp, StandardCopyOption.REPLACE_EXISTING);
                KarmaDownload.moveReplace(uniTmp, newDir.resolve("neoforge-" + latest + "-universal.jar"));
            }
            java.util.Map<Path, Path> stagedLibs = KarmaDownload.stageBundledKarmaJars(
                    stagedInstaller, updates.resolve("staged-libs"), java.util.List.of(serverDir.resolve("libraries")));
            if (!stagedLibs.isEmpty()) {
                LOGGER.info("Karma server update {} staged {} bundled karma-maven jar(s).", tag, stagedLibs.size());
            }

            java.util.List<Path> rollbackTargets = launchFiles(serverDir, current);
            Path prevMarker = updates.resolve("previous-version");
            net.neoforged.neoforge.internal.KarmaTrial.snapshot(serverDir, latest, rollbackTargets);
            try {
                Path prevTmp = updates.resolve("previous-version.karma.tmp");
                Files.writeString(prevTmp, current, java.nio.charset.StandardCharsets.UTF_8);
                KarmaDownload.moveReplace(prevTmp, prevMarker);
            } catch (Exception writePrevFail) {
                net.neoforged.neoforge.internal.KarmaTrial.rollback(serverDir, latest, rollbackTargets);
                throw writePrevFail;
            }
            Path installLog = updates.resolve("server-install.log");
            boolean ok = runInstaller(serverDir, stagedInstaller, installLog, true);
            if (!ok) {
                LOGGER.warn("Karma update {} offline install failed; retrying online. Log: {}", tag, installLog);
                ok = runInstaller(serverDir, stagedInstaller, installLog, false);
            }
            Path installedServerJar = newDir.resolve("neoforge-" + latest + "-server.jar");
            if (!ok || !Files.isRegularFile(installedServerJar)) {
                net.neoforged.neoforge.internal.KarmaTrial.rollback(serverDir, latest, rollbackTargets);
                Files.deleteIfExists(prevMarker);
                for (Path src : stagedLibs.keySet()) Files.deleteIfExists(src);
                LOGGER.warn("Karma update {} install failed (exit/log: {}). Rolled back launch files; staged jars kept in {}", tag, installLog, updates);
                return;
            }
            Path instTmp = newDir.resolve("neoforge-" + latest + "-installer.jar.karma.tmp");
            Files.copy(stagedInstaller, instTmp, StandardCopyOption.REPLACE_EXISTING);
            KarmaDownload.moveReplace(instTmp, newDir.resolve("neoforge-" + latest + "-installer.jar"));
            if (!stagedLibs.isEmpty()) {
                applyStagedLibsOnServer(serverDir, updates, stagedLibs);
            }

            Files.deleteIfExists(stagedInstaller);
            if (stagedUniversal != null) Files.deleteIfExists(stagedUniversal);
            // Docker/entrypoint setups often hardcode @libraries/.../<old>/unix_args.txt.
            // Point those args files at the new release too, while keeping the old directory name usable.
            for (String argsName : new String[] { "unix_args.txt", "win_args.txt" }) {
                Path newArgs = newDir.resolve(argsName);
                if (Files.isRegularFile(newArgs)) {
                    Path dstArgs = currentDir.resolve(argsName);
                    Path tmpArgs = dstArgs.resolveSibling(argsName + ".karma.tmp");
                    try {
                        Files.copy(newArgs, tmpArgs, StandardCopyOption.REPLACE_EXISTING);
                        KarmaDownload.moveReplace(tmpArgs, dstArgs);
                    } catch (Exception e) {
                        try { Files.deleteIfExists(tmpArgs); } catch (Exception ignored) {}
                        LOGGER.debug("Karma server update could not update {} args shim: {}", argsName, e.toString());
                    }
                }
            }
            LOGGER.info("Karma update {} installed into {} (current {}). Restart the server to apply.", tag, newDir, current);
        } catch (Exception e) {
            LOGGER.warn("Karma server update check skipped: {}", e.toString());
        }
    }

    private static void applyStagedLibsOnServer(Path serverDir, Path updates, java.util.Map<Path, Path> stagedLibs) {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        try {
            if (!windows) {
                // POSIX atomic rename leaves open jar inodes intact on the running JVM.
                for (var entry : stagedLibs.entrySet()) {
                    Path dst = entry.getValue();
                    if (dst.getParent() != null) Files.createDirectories(dst.getParent());
                    Path tmp = dst.resolveSibling(dst.getFileName().toString() + ".karma.tmp");
                    Files.copy(entry.getKey(), tmp, StandardCopyOption.REPLACE_EXISTING);
                    KarmaDownload.moveReplace(tmp, dst);
                    Files.deleteIfExists(entry.getKey());
                }
                return;
            }
            Path ps1 = updates.resolve("apply-karma-server-libs.ps1");
            Path log = updates.resolve("apply-libs.log");
            StringBuilder sb = new StringBuilder();
            sb.append("$ErrorActionPreference='Stop'\n");
            sb.append("$pidToWait=").append(ProcessHandle.current().pid()).append("\n");
            sb.append("$log='").append(log.toAbsolutePath().toString().replace("'", "''")).append("'\n");
            sb.append("$script:applied = @()\n");
            sb.append("function Apply-Atomic([string]$src, [string]$dst) {\n");
            sb.append("  $dir = Split-Path -Parent $dst\n");
            sb.append("  if (-not (Test-Path -LiteralPath $dir)) { New-Item -ItemType Directory -Path $dir -Force | Out-Null }\n");
            sb.append("  $tmp = $dst + '.karma.tmp'\n");
            sb.append("  $bak = $dst + '.karma.bak'\n");
            sb.append("  for ($i = 0; $i -lt 5; $i++) {\n");
            sb.append("    try {\n");
            sb.append("      Copy-Item -LiteralPath $src -Destination $tmp -Force\n");
            sb.append("      if (Test-Path -LiteralPath $dst) {\n");
            sb.append("        if (Test-Path -LiteralPath $bak) { Remove-Item -LiteralPath $bak -Force }\n");
            sb.append("        [System.IO.File]::Replace($tmp, $dst, $bak, $true)\n");
            sb.append("        $script:applied += [PSCustomObject]@{ Dst = $dst; Bak = $bak; Existed = $true }\n");
            sb.append("      } else {\n");
            sb.append("        [System.IO.File]::Move($tmp, $dst)\n");
            sb.append("        $script:applied += [PSCustomObject]@{ Dst = $dst; Bak = $null; Existed = $false }\n");
            sb.append("      }\n");
            sb.append("      return\n");
            sb.append("    } catch {\n");
            sb.append("      if (Test-Path -LiteralPath $tmp) { Remove-Item -LiteralPath $tmp -Force -ErrorAction SilentlyContinue }\n");
            sb.append("      if ($i -eq 4) { throw }\n");
            sb.append("      Start-Sleep -Milliseconds (300 * ($i + 1))\n");
            sb.append("    }\n");
            sb.append("  }\n");
            sb.append("}\n");
            sb.append("try {\n");
            sb.append("  Wait-Process -Id $pidToWait -ErrorAction SilentlyContinue\n");
            sb.append("  Start-Sleep -Milliseconds 600\n");
            for (var entry : stagedLibs.entrySet()) {
                String s = entry.getKey().toAbsolutePath().toString().replace("'", "''");
                String d = entry.getValue().toAbsolutePath().toString().replace("'", "''");
                sb.append("  Apply-Atomic '").append(s).append("' '").append(d).append("'\n");
            }
            for (var entry : stagedLibs.entrySet()) {
                String s = entry.getKey().toAbsolutePath().toString().replace("'", "''");
                sb.append("  Remove-Item -LiteralPath '").append(s).append("' -Force -ErrorAction SilentlyContinue\n");
            }
            sb.append("  foreach ($item in $script:applied) { if ($item.Bak -and (Test-Path -LiteralPath $item.Bak)) { Remove-Item -LiteralPath $item.Bak -Force -ErrorAction SilentlyContinue } }\n");
            sb.append("  Add-Content -LiteralPath $log -Encoding UTF8 -Value ('OK ' + (Get-Date -Format o))\n");
            sb.append("} catch {\n");
            sb.append("  for ($idx = $script:applied.Count - 1; $idx -ge 0; $idx--) {\n");
            sb.append("    $item = $script:applied[$idx]\n");
            sb.append("    try {\n");
            sb.append("      if ($item.Existed -and $item.Bak -and (Test-Path -LiteralPath $item.Bak)) {\n");
            sb.append("        [System.IO.File]::Replace($item.Bak, $item.Dst, $null, $true)\n");
            sb.append("      } elseif (-not $item.Existed -and (Test-Path -LiteralPath $item.Dst)) {\n");
            sb.append("        Remove-Item -LiteralPath $item.Dst -Force -ErrorAction SilentlyContinue\n");
            sb.append("      }\n");
            sb.append("    } catch {}\n");
            sb.append("  }\n");
            sb.append("  Add-Content -LiteralPath $log -Encoding UTF8 -Value ('ERROR ' + $_.Exception.Message)\n");
            sb.append("  exit 1\n");
            sb.append("}\n");
            Files.writeString(ps1, "\uFEFF" + sb.toString(), java.nio.charset.StandardCharsets.UTF_8);
            new ProcessBuilder("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-WindowStyle", "Hidden", "-Command",
                    "Start-Process -FilePath 'powershell.exe' -WindowStyle Hidden -ArgumentList @('-NoProfile','-ExecutionPolicy','Bypass','-WindowStyle','Hidden','-File','\"" + ps1.toAbsolutePath().toString().replace("'", "''") + "\"')")
                    .directory(serverDir.toFile())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
        } catch (Exception e) {
            LOGGER.warn("Failed to schedule staged karma-maven jar swap: {}", e.toString());
        }
    }

    private static boolean runInstaller(Path serverDir, Path installer, Path logFile, boolean offline) throws Exception {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        Path java = Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java");
        ProcessBuilder pb = new ProcessBuilder(
                java.toString(), "-jar", installer.toString(),
                "--installServer", serverDir.toString());
        if (offline) pb.command().add("--offline");
        pb.directory(serverDir.toFile());
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
        Process p = pb.start();
        boolean finished = p.waitFor(180, TimeUnit.SECONDS);
        if (!finished) {
            p.destroyForcibly().waitFor();
            return false;
        }
        return p.exitValue() == 0;
    }

    private static boolean isAllowedDownloadUrl(String url) {
        return KarmaDownload.isAllowedDownloadUrl(url);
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
            if (name == null || dl == null || !isAllowedDownloadUrl(dl)) continue;
            if (name.matches("[A-Za-z0-9._-]+") && name.toLowerCase(Locale.ROOT).endsWith(suffix)) return new Asset(name, dl);
        }
        return null;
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
