/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.logging.LogUtils;
import java.io.InputStream;
import net.neoforged.neoforge.internal.KarmaDownload;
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
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;
import net.neoforged.fml.loading.FMLLoader;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

/** Lightweight OTA update check + client auto-install (applies on next launch). */
public final class KarmaUpdateChecker {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final String DEFAULT_URL = "https://api.github.com/repos/leftymods/Karma-NeoForge/releases/latest";
    private static final AtomicReference<Result> RESULT = new AtomicReference<>(Result.NONE);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final AtomicBoolean CHECKING = new AtomicBoolean(false);
    private static final AtomicBoolean APPLYING = new AtomicBoolean(false);
    private static final AtomicBoolean CANCEL_REQUESTED = new AtomicBoolean(false);
    private static volatile String lastCheckEtag = "";
    private static volatile JsonObject lastCheckJson;
    private static volatile JsonObject release;
    private static volatile Path lastGameDir;
    private static volatile boolean started;
    private static final AtomicBoolean SHUTDOWN_HOOK = new AtomicBoolean(false);
    private static final java.util.concurrent.atomic.AtomicReference<Progress> PROGRESS = new java.util.concurrent.atomic.AtomicReference<>(Progress.NONE);
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(12))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private static final java.util.concurrent.ExecutorService UPDATE_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "karma-update-checker");
                t.setDaemon(true);
                return t;
            });

    private KarmaUpdateChecker() {}

    public static void watchStartup(Path root) {
        lastGameDir = root;
        net.neoforged.neoforge.internal.KarmaBetaConfig.loadClient(root);
        net.neoforged.neoforge.internal.KarmaRustRuntime.initialize(root);
        Path patch = findPatchJson(root);
        String current = normalize(currentVersion());
        KarmaClientDefaults.applyOnce(root, patch, current);
        KarmaFpsDefaults.applyOnce(root);
        if (patch == null) return;
        Path instance = resolveInstanceRoot(patch);
        if (instance == null) return;
        Set<Path> targetSet = new LinkedHashSet<>();
        targetSet.add(patch.toAbsolutePath().normalize());
        targetSet.add(instance.resolve("mmc-pack.json").toAbsolutePath().normalize());
        targetSet.add(instance.resolve("instance.cfg").toAbsolutePath().normalize());
        for (Path base : findLibraryBases(root, patch, current)) {
            targetSet.add(base.resolve(KarmaDownload.EARLYDISPLAY_REL).toAbsolutePath().normalize());
            targetSet.add(base.resolve(KarmaDownload.MODLAUNCHER_REL).toAbsolutePath().normalize());
        }
        net.neoforged.neoforge.internal.KarmaTrial.watch(root, current, new ArrayList<>(targetSet));
        if (SHUTDOWN_HOOK.compareAndSet(false, true)) {
            net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.GameShuttingDownEvent event) ->
                    net.neoforged.neoforge.internal.KarmaTrial.confirmOnShutdown(root, normalize(currentVersion())));
        }
    }

    public static synchronized void start() {
        if (started) return;
        started = true;
        checkNow();
    }

    public static synchronized void checkNow() {
        if (APPLYING.get() || RESULT.get().status() == Status.READY) return;
        String url = updateUrl();
        if (url == null) {
            RESULT.set(Result.DISABLED);
            return;
        }
        if (!CHECKING.compareAndSet(false, true)) return;
        Result previous = RESULT.get();
        RESULT.set(new Result(false, previous.latest(), previous.url(), null, null, null, null, Status.CHECKING, "Проверка обновлений..."));
        CompletableFuture.runAsync(() -> {
            try {
                check(url);
            } finally {
                CHECKING.set(false);
            }
        }, UPDATE_EXECUTOR);
    }

    @Nullable
    private static String updateUrl() {
        String url = System.getProperty("karma.updateUrl", DEFAULT_URL);
        if (url == null) return null;
        url = url.trim();
        if (url.isEmpty() || "off".equalsIgnoreCase(url) || "false".equalsIgnoreCase(url)) return null;
        return url;
    }

    public static Result result() {
        return RESULT.get();
    }

    /** Live download/install progress for the update screen. */
    public static Progress progress() {
        return PROGRESS.get();
    }

    public record Progress(String phase, String label, float fraction, long bytesDone, long bytesTotal, long bytesPerSec, long deltaSavedBytes) {
        static final Progress NONE = new Progress("", "", 0f, 0L, 0L, 0L, 0L);

        public Progress(String phase, String label, float fraction) {
            this(phase, label, fraction, 0L, 0L, 0L, 0L);
        }
    }

    public static void cancel() {
        CANCEL_REQUESTED.set(true);
    }

    public static boolean isCancelRequested() {
        return CANCEL_REQUESTED.get();
    }

    public static synchronized void retry(Path gameDir) {
        lastGameDir = gameDir;
        if (APPLYING.get()) return;
        Result r = RESULT.get();
        if (r.available() && r.status() != Status.READY && r.status() != Status.DOWNLOADING && r.status() != Status.CHECKING) {
            downloadAndApply(gameDir);
        } else if (r.status() != Status.READY && r.status() != Status.DOWNLOADING && r.status() != Status.CHECKING) {
            checkNow();
        }
    }

    public static synchronized void downloadAndApply(Path gameDir) {
        lastGameDir = gameDir;
        if (CHECKING.get() || RESULT.get().status() == Status.READY) return;
        Result r = RESULT.get();
        if (!r.available()) return;
        if (r.installerUrl() == null && r.universalUrl() == null) {
            RESULT.set(r.withStatus(Status.FAILED, "В релизе нет файлов обновления"));
            return;
        }
        if (!APPLYING.compareAndSet(false, true)) return;
        CANCEL_REQUESTED.set(false);
        PROGRESS.set(new Progress("download", "Подготовка...", 0f));
        RESULT.set(r.withStatus(Status.DOWNLOADING, "Загрузка обновления..."));
        var progress = new KarmaDownload.Progress() {
            @Override
            public void update(String phase, String label, float fraction) {
                PROGRESS.set(new Progress(phase, label, fraction));
            }

            @Override
            public void updateStats(String phase, String label, float fraction, long bytesDone, long bytesTotal, long bytesPerSec, long deltaSavedBytes) {
                PROGRESS.set(new Progress(phase, label, fraction, bytesDone, bytesTotal, bytesPerSec, deltaSavedBytes));
            }
        };
        CompletableFuture.runAsync(() -> {
            try {
                Path updates = gameDir.resolve("karma-updates");
                Files.createDirectories(updates);
                Map<String, KarmaDownload.ManifestAsset> manifest =
                        KarmaDownload.verifyReleaseManifestIfConfigured(HTTP_CLIENT, release, updates, CANCEL_REQUESTED);
                String currentVer = normalize(currentVersion());
                String newVer = normalize(r.latest() == null ? "" : r.latest());
                if (newVer.isEmpty()) throw new IllegalStateException("empty latest version");
                Path patchJson = findPatchJson(gameDir);
                Set<Path> bases = findLibraryBases(gameDir, patchJson, currentVer);
                Path previous = bases.stream().findFirst().map(base -> base.resolve("net/neoforged/neoforge").resolve(currentVer)).orElse(updates);
                Path instFile = null;
                Path uniFile = null;
                long instWeight = r.installerName() != null ? assetWeight(r.installerName(), currentVer) : 0;
                long uniWeight = r.universalName() != null ? assetWeight(r.universalName(), currentVer) : 0;
                long totalWeight = instWeight + uniWeight;
                boolean hasInst = r.installerUrl() != null && r.installerName() != null;
                boolean hasUni = r.universalUrl() != null && r.universalName() != null;
                if (hasInst) instFile = updates.resolve(r.installerName());
                if (hasUni) uniFile = updates.resolve(r.universalName());
                if (hasInst && hasUni) {
                    downloadPairParallel(progress, instFile, uniFile, instWeight, uniWeight, totalWeight,
                            r, newVer, previous, currentVer, manifest);
                } else if (hasInst) {
                    fetchWeighted(progress, 0L, instWeight, totalWeight, HTTP_CLIENT, release, r.installerUrl(), instFile, newVer,
                            previous.resolve("neoforge-" + currentVer + "-installer.jar"), currentVer, manifest);
                } else if (hasUni) {
                    fetchWeighted(progress, 0L, uniWeight, totalWeight, HTTP_CLIENT, release, r.universalUrl(), uniFile, newVer,
                            previous.resolve("neoforge-" + currentVer + "-universal.jar"), currentVer, manifest);
                }
                if (instFile == null && uniFile == null) throw new IllegalStateException("no downloaded jar");
                if (instFile != null) verifyZip(instFile, "version.json");
                if (uniFile != null) verifyZip(uniFile, null);
                List<FileOp> ops = new ArrayList<>();
                Set<Path> deleteCaches = new LinkedHashSet<>();
                if (patchJson == null || bases.isEmpty()) {
                    if (instFile == null) {
                        throw new IllegalStateException("no installer jar for standard launcher update");
                    }
                    Path finalInst = instFile;
                    // Keep base installer & universal JARs in libraries/ so future .kdl delta updates work on TLauncher too.
                    Path stdVersionDir = gameDir.resolve("libraries/net/neoforged/neoforge").resolve(newVer);
                    Files.createDirectories(stdVersionDir);
                    copy(finalInst, stdVersionDir.resolve("neoforge-" + newVer + "-installer.jar"));
                    if (uniFile != null) {
                        copy(uniFile, stdVersionDir.resolve("neoforge-" + newVer + "-universal.jar"));
                    }
                    Path installLog = updates.resolve("install-" + newVer + ".log");
                    Path javaBin = KarmaClientDefaults.installedJavaExecutable(gameDir);
                    if (javaBin != null) {
                        // Prefer console java.exe over javaw.exe so stdout/stderr and exit codes work cleanly.
                        Path consoleJava = javaBin.resolveSibling("java.exe");
                        if (Files.isRegularFile(consoleJava)) {
                            javaBin = consoleJava;
                        }
                    }
                    if (javaBin == null || !Files.isRegularFile(javaBin)) {
                        javaBin = Path.of(System.getProperty("java.home"), "bin",
                                java.io.File.separatorChar == '\\' ? "java.exe" : "java");
                    }
                    if (!Files.isRegularFile(javaBin)) {
                        javaBin = Path.of(System.getProperty("java.home"), "bin", "javaw.exe");
                    }
                    if (!Files.isRegularFile(javaBin)) {
                        javaBin = Path.of(System.getProperty("java.home"), "bin", "java");
                    }
                    Path finalJava = javaBin.toAbsolutePath().normalize();
                    Path absGameDir = gameDir.toAbsolutePath().normalize();
                    Path absInst = finalInst.toAbsolutePath().normalize();
                    boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
                    if (windows) {
                        Path ps1 = updates.resolve("install-karma-" + newVer + ".ps1");
                        StringBuilder sb = new StringBuilder();
                        sb.append("$ErrorActionPreference='Continue'\n");
                        sb.append("$pidToWait=").append(ProcessHandle.current().pid()).append("\n");
                        sb.append("$log='").append(esc(installLog.toAbsolutePath().toString())).append("'\n");
                        sb.append("try {\n");
                        sb.append("  ('PENDING pid=' + $pidToWait + ' ' + (Get-Date -Format o)) | Out-File -LiteralPath $log -Encoding UTF8\n");
                        sb.append("  Wait-Process -Id $pidToWait -ErrorAction SilentlyContinue\n");
                        sb.append("  Start-Sleep -Milliseconds 1200\n");
                        sb.append("  ('START ' + (Get-Date -Format o)) | Add-Content -LiteralPath $log -Encoding UTF8\n");
                        sb.append("  Set-Location -LiteralPath '").append(esc(absGameDir.toString())).append("'\n");
                        sb.append("  & '").append(esc(finalJava.toString()))
                                .append("' -jar '").append(esc(absInst.toString()))
                                .append("' --install-client '").append(esc(absGameDir.toString()))
                                .append("' 1> ($log + '.out') 2> ($log + '.err')\n");
                        sb.append("  $code = $LASTEXITCODE\n");
                        sb.append("  ('EXIT ' + $code + ' ' + (Get-Date -Format o)) | Add-Content -LiteralPath $log -Encoding UTF8\n");
                        sb.append("  if ($code -eq 0) {\n");
                        sb.append("    ('OK Karma NeoForge ").append(esc(newVer)).append(" installed') | Add-Content -LiteralPath $log -Encoding UTF8\n");
                        sb.append("  } else {\n");
                        sb.append("    ('FAIL code=' + $code) | Add-Content -LiteralPath $log -Encoding UTF8\n");
                        sb.append("  }\n");
                        sb.append("} catch { ('ERROR ' + $_.Exception.Message) | Add-Content -LiteralPath $log -Encoding UTF8 }\n");
                        Files.writeString(ps1, "\uFEFF" + sb.toString(), StandardCharsets.UTF_8);
                        // Launch detached PowerShell directly (avoids cmd.exe quote-stripping on paths with spaces).
                        new ProcessBuilder("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass",
                                "-WindowStyle", "Hidden", "-Command",
                                "Start-Process -FilePath 'powershell.exe' -WindowStyle Hidden -ArgumentList @('-NoProfile','-ExecutionPolicy','Bypass','-WindowStyle','Hidden','-File','\"" + esc(ps1.toAbsolutePath().toString()) + "\"')")
                                .directory(absGameDir.toFile())
                                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                                .redirectError(ProcessBuilder.Redirect.DISCARD)
                                .start();
                        LOGGER.info("Launched detached TLauncher installer script: {} (java={})", ps1, finalJava);
                    } else {
                        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                            try {
                                new ProcessBuilder(finalJava.toString(), "-jar", absInst.toString(),
                                        "--install-client", absGameDir.toString())
                                        .directory(absGameDir.toFile())
                                        .redirectErrorStream(true)
                                        .redirectOutput(installLog.toFile())
                                        .start();
                            } catch (Exception ex) {
                                LOGGER.warn("Failed to launch installer on exit: {}", ex.toString());
                            }
                        }, "karma-client-installer"));
                    }
                    PROGRESS.set(new Progress("ready", "Обновление готово", 1f));
                    RESULT.set(r.withStatus(Status.READY, "Обновление загружено"));
                    LOGGER.info("Karma update {} ready for standard/TLauncher install on exit: {}", newVer, finalInst);
                    return;
                }

                if (!bases.isEmpty()) {
                    for (Path base : bases) {
                        Path versionDir = base.resolve("net").resolve("neoforged").resolve("neoforge").resolve(newVer);
                        Files.createDirectories(versionDir);
                        if (instFile != null) copy(instFile, versionDir.resolve("neoforge-" + newVer + "-installer.jar"));
                        if (uniFile != null) copy(uniFile, versionDir.resolve("neoforge-" + newVer + "-universal.jar"));
                        deleteCaches.add(versionDir.resolve("neoforge-" + newVer + "-client.jar"));
                    }
                    // Stage updated karma-maven jars (earlydisplay & modlauncher) so live open JARs are swapped safely post-exit.
                    if (instFile != null) {
                        Map<Path, Path> stagedLibs = KarmaDownload.stageBundledKarmaJars(instFile, updates.resolve("staged-libs"), bases);
                        for (Map.Entry<Path, Path> entry : stagedLibs.entrySet()) {
                            ops.add(new FileOp(entry.getKey(), entry.getValue()));
                        }
                        if (!stagedLibs.isEmpty()) {
                            LOGGER.info("Staged {} bundled karma-maven jar(s) (earlydisplay/modlauncher) for post-exit swap", stagedLibs.size());
                        }
                    }
                }

                if (patchJson != null && !bases.isEmpty()) {
                    Path instanceRoot = resolveInstanceRoot(patchJson);
                    if (instanceRoot == null) throw new IllegalStateException("invalid patchJson path: " + patchJson);
                    preparePatchJson(patchJson, updates, instFile, uniFile, currentVer, newVer, bases,
                            r.installerUrl(), r.universalUrl());
                    ops.add(new FileOp(updates.resolve("patch-net.neoforged.json"), patchJson));
                    Path mmc = instanceRoot.resolve("mmc-pack.json");
                    if (Files.isRegularFile(mmc) && prepareMmcPack(mmc, updates, newVer)) {
                        ops.add(new FileOp(updates.resolve("mmc-pack.json"), mmc));
                    }
                    Path cfg = instanceRoot.resolve("instance.cfg");
                    if (Files.isRegularFile(cfg) && prepareInstanceCfg(cfg, updates, currentVer, newVer)) {
                        ops.add(new FileOp(updates.resolve("instance.cfg"), cfg));
                    }
                }

                PROGRESS.set(new Progress("install", "Подготовка установки...", 0.95f));
                net.neoforged.neoforge.internal.KarmaTrial.snapshot(gameDir, newVer, ops.stream().map(FileOp::target).toList());
                try {
                    writeApplyScript(gameDir, updates, ops, deleteCaches);
                } catch (Exception failure) {
                    net.neoforged.neoforge.internal.KarmaTrial.confirm(gameDir, newVer);
                    throw failure;
                }
                PROGRESS.set(new Progress("ready", "Обновление готово", 1f));
                RESULT.set(r.withStatus(Status.READY, "Обновление загружено"));
                LOGGER.info("Karma update {} downloaded; prepared apply on exit (roots={}, ops={}, current={})", r.latest(), bases.size(), ops.size(), currentVer);
            } catch (java.util.concurrent.CancellationException ce) {
                LOGGER.info("Karma update download cancelled by user");
                PROGRESS.set(Progress.NONE);
                RESULT.set(r.withStatus(Status.AVAILABLE, "Загрузка отменена"));
                APPLYING.set(false);
            } catch (Exception e) {
                String msg = formatError(e);
                LOGGER.warn("Karma update download failed: {} ({})", msg, e.toString());
                PROGRESS.set(new Progress("failed", msg, 0f));
                RESULT.set(r.withStatus(Status.FAILED, msg));
                APPLYING.set(false);
            }
        }, UPDATE_EXECUTOR);
    }

    private static long assetWeight(String name, String currentVer) {
        JsonObject rel = release;
        if (rel == null || !rel.has("assets") || !rel.get("assets").isJsonArray()) return 0;
        long full = 0;
        long delta = 0;
        String deltaName = name + ".from-" + currentVer + ".kdl";
        for (JsonElement el : rel.getAsJsonArray("assets")) {
            if (!el.isJsonObject()) continue;
            JsonObject a = el.getAsJsonObject();
            String n = str(a, "name");
            if (name.equals(n) && a.has("size")) full = a.get("size").getAsLong();
            else if (deltaName.equals(n) && a.has("size")) delta = a.get("size").getAsLong();
        }
        return delta > 0 && delta < full ? delta : full;
    }

    private static void downloadPairParallel(KarmaDownload.Progress sink, Path instFile, Path uniFile,
            long instWeight, long uniWeight, long totalWeight, Result r, String newVer, Path previous, String currentVer,
            @Nullable Map<String, KarmaDownload.ManifestAsset> manifest) throws Exception {
        final Object lock = new Object();
        final float[] frac = { 0f, 0f };
        final long[] done = { 0L, 0L };
        final long[] total = { instWeight, uniWeight };
        final long[] bps = { 0L, 0L };
        final long[] saved = { 0L, 0L };
        final String[] phase = { "download", "download" };
        final String[] label = { "Загрузка " + r.installerName(), "Загрузка " + r.universalName() };
        final float[] maxMapped = { 0f };

        java.util.function.IntFunction<KarmaDownload.Progress> perTask = idx -> new KarmaDownload.Progress() {
            @Override
            public void update(String p, String l, float f) {
                updateStats(p, l, f, done[idx], total[idx], bps[idx], saved[idx]);
            }

            @Override
            public void updateStats(String p, String l, float f, long d, long t, long b, long s) {
                synchronized (lock) {
                    phase[idx] = p;
                    label[idx] = l;
                    frac[idx] = Math.max(frac[idx], Math.max(0f, Math.min(1f, f)));
                    done[idx] = d;
                    if (t > 0) total[idx] = t;
                    bps[idx] = b;
                    saved[idx] = Math.max(saved[idx], s);
                    float combined = totalWeight > 0
                            ? (frac[0] * instWeight + frac[1] * uniWeight) / totalWeight
                            : (frac[0] + frac[1]) * 0.5f;
                    if (combined > maxMapped[0]) maxMapped[0] = combined;
                    else combined = maxMapped[0];
                    String combPhase = ("apply".equals(phase[0]) || "apply".equals(phase[1])) ? "apply"
                            : ("delta".equals(phase[0]) || "delta".equals(phase[1])) ? "delta" : "download";
                    String combLabel = frac[0] >= 1f ? label[1] : frac[1] >= 1f ? label[0] : (label[0] + " + universal");
                    sink.updateStats(combPhase, combLabel, Math.max(0f, Math.min(1f, combined)),
                            done[0] + done[1], total[0] + total[1], bps[0] + bps[1], saved[0] + saved[1]);
                }
            }
        };

        java.util.concurrent.ExecutorService dlExec = java.util.concurrent.Executors.newFixedThreadPool(2, runnable -> {
            Thread t = new Thread(runnable, "karma-ota-dl");
            t.setDaemon(true);
            return t;
        });
        try {
            java.util.concurrent.Future<?> fInst = dlExec.submit(() -> {
                KarmaDownload.fetch(HTTP_CLIENT, release, r.installerUrl(), instFile, newVer,
                        previous.resolve("neoforge-" + currentVer + "-installer.jar"), currentVer, perTask.apply(0), CANCEL_REQUESTED, manifest);
                return null;
            });
            java.util.concurrent.Future<?> fUni = dlExec.submit(() -> {
                KarmaDownload.fetch(HTTP_CLIENT, release, r.universalUrl(), uniFile, newVer,
                        previous.resolve("neoforge-" + currentVer + "-universal.jar"), currentVer, perTask.apply(1), CANCEL_REQUESTED, manifest);
                return null;
            });
            Throwable firstError = null;
            try {
                fInst.get();
            } catch (java.util.concurrent.ExecutionException ee) {
                firstError = ee.getCause();
                fUni.cancel(true);
            }
            try {
                fUni.get();
            } catch (java.util.concurrent.ExecutionException ee) {
                if (firstError == null) firstError = ee.getCause();
            } catch (java.util.concurrent.CancellationException ce) {
                if (firstError == null) firstError = ce;
            }
            if (firstError != null) {
                if (CANCEL_REQUESTED.get() && !(firstError instanceof java.util.concurrent.CancellationException)) {
                    throw new java.util.concurrent.CancellationException("Download cancelled");
                }
                if (firstError instanceof Exception ex) throw ex;
                if (firstError instanceof Error err) throw err;
                throw new RuntimeException(firstError);
            }
        } finally {
            dlExec.shutdownNow();
        }
    }

    private static void fetchWeighted(KarmaDownload.Progress sink, long baseDone, long weight, long total,
            HttpClient client, JsonObject releaseJson, String url, Path target, String version, Path base, String current,
            @Nullable Map<String, KarmaDownload.ManifestAsset> manifest) throws Exception {
        final float[] maxMapped = { 0f };
        KarmaDownload.Progress wrapped = new KarmaDownload.Progress() {
            @Override
            public void update(String phase, String label, float fraction) {
                updateStats(phase, label, fraction, 0L, 0L, 0L, 0L);
            }

            @Override
            public void updateStats(String phase, String label, float fraction, long bytesDone, long bytesTotal, long bytesPerSec, long deltaSavedBytes) {
                float mapped = fraction;
                if (total > 0 && weight > 0) {
                    mapped = (float) ((baseDone + Math.max(0f, Math.min(1f, fraction)) * weight) / total);
                }
                if (mapped < maxMapped[0]) mapped = maxMapped[0];
                else maxMapped[0] = mapped;
                sink.updateStats(phase, label, Math.max(0f, Math.min(1f, mapped)), bytesDone, bytesTotal, bytesPerSec, deltaSavedBytes);
            }
        };
        KarmaDownload.fetch(client, releaseJson, url, target, version, base, current, wrapped, CANCEL_REQUESTED, manifest);
    }

    private static String formatError(Throwable e) {
        if (e instanceof java.net.UnknownHostException) return "Нет DNS / не найден хост: " + e.getMessage();
        if (e instanceof java.net.http.HttpTimeoutException || e instanceof java.net.SocketTimeoutException) return "Таймаут соединения с GitHub";
        if (e instanceof javax.net.ssl.SSLException) return "Ошибка TLS/сертификата: " + e.getMessage();
        String msg = e.getMessage();
        if (msg == null || msg.isBlank()) return e.getClass().getSimpleName();
        if (msg.contains("HTTP 403")) return "Лимит запросов GitHub (HTTP 403) — попробуйте позже";
        if (msg.contains("Ed25519")) return "Неверная подпись релиза (Ed25519)";
        if (msg.contains("SHA-256")) return "Контрольная сумма SHA-256 не совпала";
        return msg.length() > 96 ? msg.substring(0, 96) + "..." : msg;
    }

    private static void verifyZip(Path file, @Nullable String requiredEntry) throws Exception {
        if (!Files.isRegularFile(file) || Files.size(file) == 0) {
            throw new IllegalStateException("Скачанный файл пустой: " + file.getFileName());
        }
        try (ZipFile zip = new ZipFile(file.toFile())) {
            if (zip.size() == 0) {
                throw new IllegalStateException("Скачанный файл повреждён: " + file.getFileName());
            }
            if (requiredEntry != null && zip.getEntry(requiredEntry) == null) {
                throw new IllegalStateException("В скачанном файле нет " + requiredEntry + ": " + file.getFileName());
            }
        }
    }

    private static void check(String url) {
        try {
            if (!"https".equalsIgnoreCase(URI.create(url).getScheme())) throw new IllegalArgumentException("HTTPS required");
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(12))
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "Karma-NeoForge-UpdateChecker");
            String prevEtag = lastCheckEtag;
            if (prevEtag != null && !prevEtag.isBlank() && lastCheckJson != null) {
                reqBuilder.header("If-None-Match", prevEtag);
            }
            HttpResponse<String> resp = KarmaDownload.sendWithRetry(HTTP_CLIENT, reqBuilder.GET().build(), HttpResponse.BodyHandlers::ofString);
            JsonObject json;
            if (resp.statusCode() == 304 && lastCheckJson != null) {
                json = lastCheckJson;
            } else if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                json = JsonParser.parseString(resp.body()).getAsJsonObject();
                lastCheckJson = json;
                lastCheckEtag = resp.headers().firstValue("etag").orElse("");
            } else {
                LOGGER.debug("Karma update check failed: HTTP {}", resp.statusCode());
                failCheck();
                return;
            }
            String tag = getString(json, "tag_name");
            if (tag == null || tag.isBlank()) tag = getString(json, "name");
            String html = getString(json, "html_url");
            if (tag == null || tag.isBlank()) {
                failCheck();
                return;
            }
            String latest = normalize(tag);
            String current = normalize(currentVersion());
            KarmaDownload.validateVersion(latest);
            KarmaDownload.validateVersion(current);
            String releaseUrl = html != null && !html.isBlank() ? html : "https://github.com/leftymods/Karma-NeoForge/releases";
            Path gd = lastGameDir;
            if (gd != null) {
                Path failedFile = gd.resolve("karma-updates/trial/failed");
                if (Files.isRegularFile(failedFile) && latest.equals(Files.readString(failedFile, StandardCharsets.UTF_8).trim())) {
                    RESULT.set(new Result(false, tag, releaseUrl, null, null, null, null,
                            Status.UP_TO_DATE, "Версия " + tag + " пропущена после предыдущего отката"));
                    LOGGER.info("Skipping rolled-back Karma update {}", tag);
                    return;
                }
            }
            if (!latest.isEmpty() && !latest.equals(current) && isNewer(latest, current)) {
                Asset inst = pickAsset(json, "-installer.jar");
                Asset uni = pickAsset(json, "-universal.jar");
                if (inst == null || uni == null) throw new IllegalStateException("Incomplete release");
                boolean deltaAvailable = hasDeltaAsset(json, inst.name, current) || hasDeltaAsset(json, uni.name, current);
                release = json;
                RESULT.set(new Result(true, tag, releaseUrl,
                        inst != null ? inst.name : null, inst != null ? inst.url : null,
                        uni != null ? uni.name : null, uni != null ? uni.url : null,
                        Status.AVAILABLE, null, deltaAvailable));
                LOGGER.info("Karma update available: {} (current {}, delta={})", tag, currentVersion(), deltaAvailable);
            } else {
                String ver = currentVersion();
                RESULT.set(new Result(false, tag, releaseUrl, null, null, null, null,
                        Status.UP_TO_DATE, "Установлена последняя версия" + (ver == null || ver.isBlank() ? "" : " " + ver)));
                LOGGER.info("Karma is up to date: current={}, latest={}", ver, tag);
            }
        } catch (Exception e) {
            LOGGER.debug("Karma update check failed: {}", e.toString());
            failCheck();
        }
    }

    private static void failCheck() {
        RESULT.set(new Result(false, null, "https://github.com/leftymods/Karma-NeoForge/releases",
                null, null, null, null, Status.CHECK_FAILED, "Не удалось проверить обновления"));
    }

    private static Set<Path> findLibraryBases(Path gameDir, @Nullable Path patchJson, String currentVer) {
        Set<Path> candidates = new LinkedHashSet<>();
        Path absGame = gameDir.toAbsolutePath().normalize();
        Path cursor = absGame;
        for (int i = 0; i < 5 && cursor != null; i++) {
            candidates.add(cursor.resolve("libraries"));
            candidates.add(cursor.resolve("custom-libraries"));
            cursor = cursor.getParent();
        }
        if (patchJson != null) {
            Path instanceRoot = resolveInstanceRoot(patchJson);
            if (instanceRoot != null) {
                candidates.add(instanceRoot.resolve("libraries"));
                candidates.add(instanceRoot.resolve("custom-libraries"));
            }
            try {
                JsonObject patch = JsonParser.parseString(Files.readString(patchJson, StandardCharsets.UTF_8)).getAsJsonObject();
                if (patch.has("mavenFiles") && patch.get("mavenFiles").isJsonArray()) {
                    for (JsonElement el : patch.getAsJsonArray("mavenFiles")) {
                        if (!el.isJsonObject()) continue;
                        JsonObject obj = el.getAsJsonObject();
                        String name = str(obj, "name");
                        if (name == null || !name.contains(":neoforge:")) continue;
                        JsonObject artifact = artifact(obj);
                        if (artifact != null) addFileUrlBase(candidates, str(artifact, "url"));
                    }
                }
            } catch (Exception ignored) {}
        }
        Set<Path> bases = new LinkedHashSet<>();
        for (Path base : candidates) {
            if (!Files.isDirectory(base)) continue;
            if (currentVer.isEmpty() || Files.isDirectory(base.resolve("net").resolve("neoforged").resolve("neoforge").resolve(currentVer))) {
                bases.add(base.toAbsolutePath().normalize());
            }
        }
        return bases;
    }

    private static void addFileUrlBase(Set<Path> out, @Nullable String url) {
        try {
            if (url == null || !url.regionMatches(true, 0, "file:", 0, 5)) return;
            String normalized = Path.of(URI.create(url)).toAbsolutePath().normalize().toString().replace('\\', '/');
            int idx = normalized.toLowerCase(Locale.ROOT).indexOf("/net/neoforged/neoforge/");
            if (idx > 0) out.add(Path.of(normalized.substring(0, idx)));
        } catch (Exception ignored) {}
    }

    private static void preparePatchJson(Path patchJson, Path updates, @Nullable Path instFile, @Nullable Path uniFile,
            String currentVer, String newVer, Set<Path> bases,
            @Nullable String fallbackInstallerUrl, @Nullable String fallbackUniversalUrl) throws Exception {
        JsonObject patch = JsonParser.parseString(Files.readString(patchJson, StandardCharsets.UTF_8)).getAsJsonObject();
        JsonObject newVersionJson = readZipJson(instFile, "version.json");
        JsonObject newProfile = readZipJson(instFile, "install_profile.json");
        JsonObject oldVersionJson = readOldInstallerJson(bases, currentVer, "version.json");
        JsonObject oldProfile = readOldInstallerJson(bases, currentVer, "install_profile.json");

        Map<String, JsonElement> oldLibs = libraryMap(patch.get("libraries"));
        Set<String> oldVersionNames = libraryNames(oldVersionJson == null ? null : oldVersionJson.get("libraries"));
        Set<String> newBundledGA = new LinkedHashSet<>();
        if (newVersionJson != null && newVersionJson.has("libraries") && newVersionJson.get("libraries").isJsonArray()) {
            for (JsonElement el : newVersionJson.getAsJsonArray("libraries")) {
                if (!el.isJsonObject()) continue;
                String name = str(el.getAsJsonObject(), "name");
                if (name != null && isKarmaBundledCoordinate(name)) {
                    newBundledGA.add(groupArtifact(name));
                }
            }
        }
        Set<String> excludedLibs = new LinkedHashSet<>();
        for (String oldName : oldVersionNames) {
            if (!oldLibs.containsKey(oldName)) excludedLibs.add(oldName);
        }
        if (oldVersionJson == null) {
            excludedLibs.addAll(defaultSkippedLibraries());
        }
        JsonArray newLibs = new JsonArray();
        Set<String> addedLibs = new LinkedHashSet<>();
        for (Map.Entry<String, JsonElement> e : oldLibs.entrySet()) {
            String key = e.getKey();
            // Always let fresh newVersionJson entries replace earlydisplay/modlauncher coordinates so sha1/size/url stay current.
            boolean overriddenByNewBundled = isKarmaBundledCoordinate(key) && newBundledGA.contains(groupArtifact(key));
            if (!oldVersionNames.contains(key) && !overriddenByNewBundled) {
                newLibs.add(e.getValue().deepCopy());
                addedLibs.add(key);
            }
        }
        if (newVersionJson != null && newVersionJson.has("libraries")) {
            for (JsonElement el : newVersionJson.getAsJsonArray("libraries")) {
                if (!el.isJsonObject()) continue;
                String name = str(el.getAsJsonObject(), "name");
                if (name == null) continue;
                if (excludedLibs.contains(name) && !oldLibs.containsKey(name)) continue;
                if (!addedLibs.add(name)) continue;
                newLibs.add(el.deepCopy());
            }
            patch.add("libraries", newLibs);
        }

        String mca = str(patch, "minecraftArguments");
        if (mca != null) {
            if (newVersionJson != null) {
                Map<String, String> fml = extractFmlArgs(newVersionJson);
                if (!fml.containsKey("--fml.neoForgeVersion")) fml.put("--fml.neoForgeVersion", newVer);
                for (Map.Entry<String, String> e : fml.entrySet()) {
                    mca = replaceFlagValue(mca, e.getKey(), e.getValue());
                }
            } else {
                mca = replaceFlagValue(mca, "--fml.neoForgeVersion", newVer);
            }
            patch.addProperty("minecraftArguments", mca);
        }
        patch.addProperty("version", newVer);
        patch.addProperty("releaseTime", Instant.now().toString());

        Map<String, JsonElement> oldMaven = libraryMap(patch.get("mavenFiles"));
        String oldInstallerUrl = null;
        String oldUniversalUrl = null;
        for (Map.Entry<String, JsonElement> e : oldMaven.entrySet()) {
            String name = e.getKey();
            if (!e.getValue().isJsonObject()) continue;
            JsonObject artifact = artifact(e.getValue().getAsJsonObject());
            if (artifact == null) continue;
            String url = str(artifact, "url");
            if (name.startsWith("net.neoforged:neoforge:") && name.endsWith(":installer")) oldInstallerUrl = url;
            if (name.startsWith("net.neoforged:neoforge:") && name.endsWith(":universal")) oldUniversalUrl = url;
        }
        String oldUrlTemplate = oldInstallerUrl != null ? oldInstallerUrl : oldUniversalUrl;
        Set<String> oldProfileNames = libraryNames(oldProfile == null ? null : oldProfile.get("libraries"));
        Set<String> excludedMaven = new LinkedHashSet<>();
        for (String oldName : oldProfileNames) {
            if (!oldMaven.containsKey(oldName)) excludedMaven.add(oldName);
        }
        if (oldProfile == null) {
            excludedMaven.addAll(defaultSkippedLibraries());
        }

        JsonArray newMaven = new JsonArray();
        if (instFile != null) {
            String path = "net/neoforged/neoforge/" + newVer + "/neoforge-" + newVer + "-installer.jar";
            JsonObject entry = new JsonObject();
            entry.addProperty("name", "net.neoforged:neoforge:" + newVer + ":installer");
            JsonObject downloads = new JsonObject();
            JsonObject artifact = new JsonObject();
            artifact.addProperty("path", path);
            artifact.addProperty("sha1", sha1(instFile));
            artifact.addProperty("size", Files.size(instFile));
            String url = replaceNeoForgePath(oldInstallerUrl, oldUrlTemplate, path, fallbackInstallerUrl);
            if (url != null) artifact.addProperty("url", url);
            downloads.add("artifact", artifact);
            entry.add("downloads", downloads);
            newMaven.add(entry);
        }
        if (newProfile != null && newProfile.has("libraries")) {
            for (JsonElement el : newProfile.getAsJsonArray("libraries")) {
                if (!el.isJsonObject()) continue;
                JsonObject entry = el.getAsJsonObject().deepCopy();
                String name = str(entry, "name");
                if (name == null) continue;
                if (excludedMaven.contains(name) && !oldMaven.containsKey(name)) continue;
                if (name.startsWith("net.neoforged:neoforge:") && name.endsWith(":universal") && uniFile != null) {
                    JsonObject downloads = entry.has("downloads") && entry.get("downloads").isJsonObject()
                            ? entry.getAsJsonObject("downloads") : new JsonObject();
                    JsonObject artifact = downloads.has("artifact") && downloads.get("artifact").isJsonObject()
                            ? downloads.getAsJsonObject("artifact") : new JsonObject();
                    String path = "net/neoforged/neoforge/" + newVer + "/neoforge-" + newVer + "-universal.jar";
                    entry.addProperty("name", "net.neoforged:neoforge:" + newVer + ":universal");
                    artifact.addProperty("path", path);
                    artifact.addProperty("sha1", sha1(uniFile));
                    artifact.addProperty("size", Files.size(uniFile));
                    String url = replaceNeoForgePath(oldUniversalUrl, oldUrlTemplate, path, fallbackUniversalUrl);
                    if (url == null) {
                        // Keep the URL from the new installer's profile when the old patch had no matching template.
                        url = str(artifact, "url");
                    }
                    if (url != null) artifact.addProperty("url", url);
                    downloads.add("artifact", artifact);
                    entry.add("downloads", downloads);
                }
                newMaven.add(entry);
            }
        }
        patch.add("mavenFiles", newMaven);
        Files.writeString(updates.resolve("patch-net.neoforged.json"), GSON.toJson(patch), StandardCharsets.UTF_8);
    }

    private static boolean prepareMmcPack(Path mmc, Path updates, String newVer) throws Exception {
        JsonObject pack = JsonParser.parseString(Files.readString(mmc, StandardCharsets.UTF_8)).getAsJsonObject();
        boolean changed = false;
        if (pack.has("components") && pack.get("components").isJsonArray()) {
            for (JsonElement el : pack.getAsJsonArray("components")) {
                if (!el.isJsonObject()) continue;
                JsonObject comp = el.getAsJsonObject();
                if (!"net.neoforged".equals(str(comp, "uid"))) continue;
                comp.addProperty("version", newVer);
                if (comp.has("cachedVersion")) comp.addProperty("cachedVersion", newVer);
                changed = true;
            }
        }
        if (changed) Files.writeString(updates.resolve("mmc-pack.json"), GSON.toJson(pack), StandardCharsets.UTF_8);
        return changed;
    }

    private static boolean prepareInstanceCfg(Path cfg, Path updates, String oldVer, String newVer) throws Exception {
        if (oldVer.isEmpty() || oldVer.equals(newVer)) return false;
        String text = Files.readString(cfg, StandardCharsets.UTF_8);
        String updated = text
                .replace("neoforge/" + oldVer + "/neoforge-" + oldVer + "-", "neoforge/" + newVer + "/neoforge-" + newVer + "-")
                .replace("neoforge\\" + oldVer + "\\neoforge-" + oldVer + "-", "neoforge\\" + newVer + "\\neoforge-" + newVer + "-");
        if (updated.equals(text)) return false;
        Files.writeString(updates.resolve("instance.cfg"), updated, StandardCharsets.UTF_8);
        return true;
    }

    private static Map<String, JsonElement> libraryMap(@Nullable JsonElement libraries) {
        Map<String, JsonElement> out = new LinkedHashMap<>();
        if (libraries == null || !libraries.isJsonArray()) return out;
        for (JsonElement el : libraries.getAsJsonArray()) {
            if (!el.isJsonObject()) continue;
            String name = str(el.getAsJsonObject(), "name");
            if (name != null) out.put(name, el);
        }
        return out;
    }

    private static Set<String> libraryNames(@Nullable JsonElement libraries) {
        return libraryMap(libraries).keySet();
    }

    private static boolean isKarmaBundledCoordinate(String name) {
        return name.startsWith("net.neoforged.fancymodloader:earlydisplay:")
                || name.startsWith("cpw.mods:modlauncher:");
    }

    private static String groupArtifact(String coord) {
        int first = coord.indexOf(':');
        if (first < 0) return coord;
        int second = coord.indexOf(':', first + 1);
        return second < 0 ? coord : coord.substring(0, second);
    }

    private static boolean hasDeltaAsset(JsonObject releaseJson, String fullName, String currentVer) {
        if (currentVer == null || currentVer.isEmpty() || !releaseJson.has("assets") || !releaseJson.get("assets").isJsonArray()) {
            return false;
        }
        String deltaName = fullName + ".from-" + currentVer + ".kdl";
        long fullSize = -1L;
        long deltaSize = -1L;
        boolean deltaValid = false;
        for (JsonElement el : releaseJson.getAsJsonArray("assets")) {
            if (!el.isJsonObject()) continue;
            JsonObject a = el.getAsJsonObject();
            String n = str(a, "name");
            if (fullName.equals(n) && a.has("size") && a.get("size").isJsonPrimitive()) {
                fullSize = a.get("size").getAsLong();
            } else if (deltaName.equals(n) && a.has("size") && a.get("size").isJsonPrimitive()) {
                String dl = str(a, "browser_download_url");
                String digest = str(a, "digest");
                deltaSize = a.get("size").getAsLong();
                deltaValid = isAllowedDownloadUrl(dl) && digest != null && digest.startsWith("sha256:");
            }
        }
        return deltaValid && deltaSize > 0 && fullSize > 0 && deltaSize < fullSize;
    }

    private static Set<String> defaultSkippedLibraries() {
        return Set.of(
                "org.apache.logging.log4j:log4j-api:2.22.1",
                "org.apache.logging.log4j:log4j-core:2.22.1",
                "org.apache.logging.log4j:log4j-slf4j2-impl:2.22.1");
    }

    @Nullable
    private static JsonObject artifact(JsonObject library) {
        if (!library.has("downloads") || !library.get("downloads").isJsonObject()) return null;
        JsonObject downloads = library.getAsJsonObject("downloads");
        if (!downloads.has("artifact") || !downloads.get("artifact").isJsonObject()) return null;
        return downloads.getAsJsonObject("artifact");
    }

    @Nullable
    private static JsonObject readOldInstallerJson(Set<Path> bases, String currentVer, String entry) {
        if (currentVer.isEmpty()) return null;
        for (Path base : bases) {
            Path jar = base.resolve("net").resolve("neoforged").resolve("neoforge").resolve(currentVer)
                    .resolve("neoforge-" + currentVer + "-installer.jar");
            JsonObject json = readZipJson(jar, entry);
            if (json != null) return json;
        }
        return null;
    }

    @Nullable
    private static JsonObject readZipJson(@Nullable Path jar, String entry) {
        if (jar == null || !Files.isRegularFile(jar)) return null;
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            var zipEntry = zip.getEntry(entry);
            if (zipEntry == null) return null;
            try (InputStream in = zip.getInputStream(zipEntry)) {
                return JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            }
        } catch (Exception e) {
            return null;
        }
    }

    private static Map<String, String> extractFmlArgs(JsonObject versionJson) {
        Map<String, String> out = new LinkedHashMap<>();
        if (!versionJson.has("arguments") || !versionJson.get("arguments").isJsonObject()) return out;
        JsonObject args = versionJson.getAsJsonObject("arguments");
        if (!args.has("game") || !args.get("game").isJsonArray()) return out;
        JsonArray game = args.getAsJsonArray("game");
        for (int i = 0; i + 1 < game.size(); i++) {
            JsonElement flag = game.get(i);
            JsonElement value = game.get(i + 1);
            if (!flag.isJsonPrimitive() || !value.isJsonPrimitive()) continue;
            String f = flag.getAsString();
            if (f.startsWith("--fml.")) out.put(f, value.getAsString());
        }
        return out;
    }

    private static String replaceFlagValue(String args, String flag, String value) {
        Pattern p = Pattern.compile("(" + Pattern.quote(flag) + "\\s+)\\S+");
        Matcher m = p.matcher(args);
        if (m.find()) {
            return m.replaceFirst(Matcher.quoteReplacement(m.group(1) + value));
        }
        return args;
    }

    @Nullable
    private static String replaceNeoForgePath(@Nullable String oldUrl, @Nullable String oldTemplate, String newPath,
            @Nullable String fallbackUrl) {
        String url = replaceNeoForgePath(oldUrl, newPath);
        if (url == null) url = replaceNeoForgePath(oldTemplate, newPath);
        // Never emit a stale file: URL pointing to a missing drive/path (e.g. D:/ after moving to C:/).
        if (url != null && url.regionMatches(true, 0, "file:", 0, 5)) {
            try {
                if (!Files.isRegularFile(Path.of(URI.create(url)))) {
                    return fallbackUrl;
                }
            } catch (Exception ignored) {
                return fallbackUrl;
            }
        }
        return url != null ? url : fallbackUrl;
    }

    @Nullable
    private static String replaceNeoForgePath(@Nullable String oldUrl, String newPath) {
        if (oldUrl == null) return null;
        int idx = oldUrl.toLowerCase(Locale.ROOT).indexOf("/net/neoforged/neoforge/");
        if (idx <= 0) return null;
        return oldUrl.substring(0, idx + 1) + newPath;
    }

    private static String sha1(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-1");
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) digest.update(buf, 0, n);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void copy(Path source, Path target) throws Exception {
        Path parent = target.getParent();
        if (parent != null) Files.createDirectories(parent);
        Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
    }

    @Nullable
    private static Path findPatchJson(Path gameDir) {
        Path cursor = gameDir.toAbsolutePath().normalize();
        for (int i = 0; i < 5 && cursor != null; i++) {
            Path p = cursor.resolve("patches").resolve("net.neoforged.json");
            if (Files.isRegularFile(p)) return p;
            cursor = cursor.getParent();
        }
        return null;
    }

    private static void writeApplyScript(Path gameDir, Path updates, List<FileOp> ops, Set<Path> deleteCaches) throws Exception {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        if (windows) {
            Path ps1 = updates.resolve("apply-karma-update.ps1");
            Path log = updates.resolve("apply.log");
            StringBuilder sb = new StringBuilder();
            sb.append("$ErrorActionPreference='Stop'\n");
            sb.append("$pidToWait=").append(ProcessHandle.current().pid()).append("\n");
            sb.append("$log='").append(esc(log.toAbsolutePath().toString())).append("'\n");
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
            for (FileOp op : ops) {
                sb.append("  Apply-Atomic '").append(esc(op.source.toAbsolutePath().toString())).append("' '")
                        .append(esc(op.target.toAbsolutePath().toString())).append("'\n");
            }
            for (Path cache : deleteCaches) {
                sb.append("  if(Test-Path -LiteralPath '").append(esc(cache.toAbsolutePath().toString())).append("'){ Remove-Item -LiteralPath '")
                        .append(esc(cache.toAbsolutePath().toString())).append("' -Force -ErrorAction SilentlyContinue }\n");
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
            Files.writeString(ps1, "\uFEFF" + sb.toString(), StandardCharsets.UTF_8);
            Path cmd = updates.resolve("apply-karma-update.cmd");
            Files.writeString(cmd, "@echo off\r\npowershell -NoProfile -ExecutionPolicy Bypass -File \"%~dp0apply-karma-update.ps1\"\r\n", StandardCharsets.UTF_8);
            // Launch detached via Start-Process so closing the JVM or launcher process tree cannot interrupt apply.
            new ProcessBuilder("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-WindowStyle", "Hidden", "-Command",
                    "Start-Process -FilePath 'powershell.exe' -WindowStyle Hidden -ArgumentList @('-NoProfile','-ExecutionPolicy','Bypass','-WindowStyle','Hidden','-File','\"" + esc(ps1.toAbsolutePath().toString()) + "\"')")
                    .directory(gameDir.toFile())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
        } else {
            Path sh = updates.resolve("apply-karma-update.sh");
            Path log = updates.resolve("apply.log");
            StringBuilder bash = new StringBuilder();
            bash.append("#!/usr/bin/env sh\nset -eu\n");
            bash.append("PID=").append(ProcessHandle.current().pid()).append("\n");
            bash.append("LOG='").append(escSh(log.toAbsolutePath().toString())).append("'\n");
            bash.append("while kill -0 \"$PID\" 2>/dev/null; do sleep 1; done\n");
            bash.append("sleep 1\n");
            bash.append("ROLLBACK=''\n");
            bash.append("cleanup_fail() {\n");
            bash.append("  printf '%s\\n' \"$ROLLBACK\" | while IFS='|' read -r kind dst bak; do\n");
            bash.append("    [ -z \"$kind\" ] && continue\n");
            bash.append("    if [ \"$kind\" = 'R' ] && [ -f \"$bak\" ]; then mv -f \"$bak\" \"$dst\" || true; fi\n");
            bash.append("    if [ \"$kind\" = 'N' ]; then rm -f \"$dst\" || true; fi\n");
            bash.append("  done\n");
            bash.append("  printf '%s\\n' \"ERROR\" >> \"$LOG\"\n");
            bash.append("}\n");
            bash.append("trap cleanup_fail EXIT\n");
            for (FileOp op : ops) {
                String s = escSh(op.source.toAbsolutePath().toString());
                String d = escSh(op.target.toAbsolutePath().toString());
                bash.append("SRC='").append(s).append("'\n");
                bash.append("DST='").append(d).append("'\n");
                bash.append("mkdir -p \"$(dirname \"$DST\")\"\n");
                bash.append("if [ -f \"$DST\" ]; then cp -f \"$DST\" \"$DST.karma.bak\"; ROLLBACK=\"R|$DST|$DST.karma.bak\n$ROLLBACK\"; else ROLLBACK=\"N|$DST|\n$ROLLBACK\"; fi\n");
                bash.append("cp -f \"$SRC\" \"$DST.karma.tmp\" && mv -f \"$DST.karma.tmp\" \"$DST\"\n");
            }
            for (Path cache : deleteCaches) {
                bash.append("rm -f '").append(escSh(cache.toAbsolutePath().toString())).append("' || true\n");
            }
            bash.append("trap - EXIT\n");
            for (FileOp op : ops) {
                bash.append("rm -f '").append(escSh(op.target.toAbsolutePath().toString())).append(".karma.bak' || true\n");
            }
            bash.append("printf 'OK %s\\n' \"$(date -u +%Y-%m-%dT%H:%M:%SZ)\" >> \"$LOG\"\n");
            Files.writeString(sh, bash.toString(), StandardCharsets.UTF_8);
            try { sh.toFile().setExecutable(true); } catch (Throwable ignored) {}
            new ProcessBuilder("sh", "-c", "nohup sh \"$1\" >/dev/null 2>&1 &", "karma-apply", sh.toAbsolutePath().toString())
                    .directory(gameDir.toFile())
                    .redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")))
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
    private static Path resolveInstanceRoot(Path patchJson) {
        Path norm = patchJson.toAbsolutePath().normalize();
        Path parent = norm.getParent();
        return parent != null ? parent.getParent() : null;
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
            if (name == null || !isAllowedDownloadUrl(dl)) continue;
            if (name.matches("[A-Za-z0-9._-]+") && name.toLowerCase(Locale.ROOT).endsWith(suffix)) return new Asset(name, dl);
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

    private record FileOp(Path source, Path target) {}

    public enum Status { NONE, AVAILABLE, DOWNLOADING, READY, FAILED, CHECKING, UP_TO_DATE, CHECK_FAILED, DISABLED }

    public record Result(boolean available, @Nullable String latest, @Nullable String url,
            @Nullable String installerName, @Nullable String installerUrl,
            @Nullable String universalName, @Nullable String universalUrl,
            Status status, @Nullable String statusText, boolean deltaAvailable) {
        public Result(boolean available, @Nullable String latest, @Nullable String url,
                @Nullable String installerName, @Nullable String installerUrl,
                @Nullable String universalName, @Nullable String universalUrl,
                Status status, @Nullable String statusText) {
            this(available, latest, url, installerName, installerUrl, universalName, universalUrl, status, statusText, false);
        }
        static final Result NONE = new Result(false, null, null, null, null, null, null, Status.NONE, null, false);
        static final Result DISABLED = new Result(false, null, null, null, null, null, null, Status.DISABLED, "Проверка обновлений отключена", false);
        Result withStatus(Status s, @Nullable String text) {
            return new Result(available, latest, url, installerName, installerUrl, universalName, universalUrl, s, text, deltaAvailable);
        }
    }

    private record Asset(String name, String url) {}
}
