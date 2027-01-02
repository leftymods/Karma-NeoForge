/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */
package net.neoforged.neoforge.internal;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * OTA v2 download, delta (KDL1/KDL2), verification (SHA-256 + Ed25519 manifest binding),
 * Range/If-Range resume with Content-Range validation, safe redirects, TTL cache,
 * and staged bundled karma-maven jar extraction.
 */
public final class KarmaDownload {
    private static final int MAX_CHAIN_STEPS = 8;
    private static final int MAX_REDIRECTS = 5;
    private static final long RELEASE_CACHE_TTL_MS = 5L * 60L * 1000L;
    private static final Pattern CONTENT_RANGE_PATTERN = Pattern.compile("bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)", Pattern.CASE_INSENSITIVE);
    private static final Map<String, CachedRelease> RELEASE_CACHE = new ConcurrentHashMap<>();
    private static final Set<String> ALLOWED_HOSTS = Set.of(
            "github.com",
            "api.github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com"
    );

    public static final String EARLYDISPLAY_REL = "net/neoforged/fancymodloader/earlydisplay/4.0.45-karma/earlydisplay-4.0.45-karma.jar";
    public static final String MODLAUNCHER_REL = "cpw/mods/modlauncher/11.0.5-karma/modlauncher-11.0.5-karma.jar";

    private record CachedRelease(JsonObject json, long expiresAtMs, String etag) {}

    /** Verified asset entry extracted from a signed karma-manifest.json. */
    public record ManifestAsset(String digest, long size) {}

    private KarmaDownload() {}

    /** Phase, label, completion 0..1, and optional live transfer stats reported to the update UI. */
    public interface Progress {
        void update(String phase, String label, float fraction);

        default void updateStats(String phase, String label, float fraction, long bytesDone, long bytesTotal, long bytesPerSec, long deltaSavedBytes) {
            update(phase, label, fraction);
        }
    }

    public static boolean isAllowedDownloadUrl(String url) {
        if (url == null || url.isBlank()) return false;
        try {
            URI uri = URI.create(url);
            if (!"https".equalsIgnoreCase(uri.getScheme())) return false;
            String host = uri.getHost();
            if (host == null) return false;
            String lower = host.toLowerCase(Locale.ROOT);
            if (ALLOWED_HOSTS.contains(lower)) return true;
            String extra = System.getProperty("karma.ota.allowedHosts", "");
            if (!extra.isBlank()) {
                for (String h : extra.split(",")) {
                    if (lower.equals(h.trim().toLowerCase(Locale.ROOT))) return true;
                }
            }
            return false;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public static void validateVersion(String version) {
        if (version == null || !version.matches("21\\.1\\.[0-9]{1,9}")) {
            throw new IllegalArgumentException("Unsupported Karma version: " + version);
        }
    }

    public static void verify(Path file, String digest, long size, String version, boolean installer) throws Exception {
        validateVersion(version);
        if (size <= 0 || Files.size(file) != size) throw new IOException("Wrong asset size: expected " + size + ", got " + Files.size(file));
        verifySha256(file, digest);
        try (ZipFile zip = new ZipFile(file.toFile())) {
            if (installer) {
                if (zip.getEntry("install_profile.json") == null) throw new IOException("Missing installer profile");
                var entry = zip.getEntry("version.json");
                if (entry == null) throw new IOException("Missing installer version");
                try (var reader = new InputStreamReader(zip.getInputStream(entry), StandardCharsets.UTF_8)) {
                    String id = JsonParser.parseReader(reader).getAsJsonObject().get("id").getAsString();
                    if (!id.equals("neoforge-" + version)) throw new IOException("Installer version mismatch");
                }
            } else if (zip.getEntry("net/neoforged/neoforge/common/NeoForge.class") == null) {
                throw new IOException("Not a NeoForge jar");
            } else {
                var manifestEntry = zip.getEntry("META-INF/MANIFEST.MF");
                if (manifestEntry == null) throw new IOException("Missing META-INF/MANIFEST.MF");
                try (var stream = zip.getInputStream(manifestEntry)) {
                    var attributes = new java.util.jar.Manifest(stream).getAttributes("net/neoforged/neoforge/internal/versions/neoforge/");
                    if (attributes == null || !version.equals(attributes.getValue("Implementation-Version"))) {
                        throw new IOException("Universal version mismatch");
                    }
                }
            }
        }
    }

    public static void verifySha256(Path file, String expectedDigest) throws Exception {
        if (expectedDigest == null || !expectedDigest.startsWith("sha256:")) {
            throw new IOException("Missing sha256 digest");
        }
        String actual = "sha256:" + sha256Hex(file);
        if (!expectedDigest.equalsIgnoreCase(actual)) {
            throw new IOException("SHA-256 mismatch for " + file.getFileName());
        }
    }

    public static String sha256Hex(Path file) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[65536];
            for (int count; (count = input.read(buffer)) != -1;) {
                sha.update(buffer, 0, count);
            }
        }
        return HexFormat.of().formatHex(sha.digest());
    }

    /**
     * Verifies Ed25519 signature over karma-manifest.json and returns its verified asset digest map.
     * Fails closed when a pinned public key is configured (or -Dkarma.ota.requireSignature=true) and
     * the manifest/signature is missing, invalid, or empty. Returns null only when no key is configured
     * and signature verification is not required.
     */
    public static Map<String, ManifestAsset> verifyReleaseManifestIfConfigured(HttpClient client, JsonObject release, Path workDir, AtomicBoolean cancelFlag) throws Exception {
        PublicKey key = KarmaSignature.loadPinnedPublicKey();
        if (key == null) {
            if (KarmaSignature.isSignatureRequired()) {
                throw new IOException("Ed25519 public key missing while signature is required");
            }
            return null;
        }
        JsonObject manifestAsset = findAsset(release, "karma-manifest.json");
        JsonObject sigAsset = findAsset(release, "karma-manifest.json.sig");
        if (manifestAsset == null || sigAsset == null) {
            throw new IOException("Signed karma-manifest.json / .sig missing in release");
        }
        String mUrl = manifestAsset.get("browser_download_url").getAsString();
        String sUrl = sigAsset.get("browser_download_url").getAsString();
        if (!isAllowedDownloadUrl(mUrl) || !isAllowedDownloadUrl(sUrl)) {
            throw new IOException("Manifest URL not in allowlist");
        }
        Path mFile = Files.createTempFile(workDir, "karma-manifest-", ".json");
        Path sFile = Files.createTempFile(workDir, "karma-manifest-", ".sig");
        try {
            var mResp = sendWithRetry(client, HttpRequest.newBuilder(URI.create(mUrl)).timeout(Duration.ofSeconds(30))
                    .header("User-Agent", "Karma-NeoForge-UpdateChecker").GET().build(),
                    () -> HttpResponse.BodyHandlers.ofFile(mFile), cancelFlag);
            if (mResp.statusCode() != 200) throw new IOException("Manifest HTTP " + mResp.statusCode());
            if (!isAllowedDownloadUrl(mResp.uri().toString())) throw new IOException("Disallowed manifest redirect: " + mResp.uri());

            var sResp = sendWithRetry(client, HttpRequest.newBuilder(URI.create(sUrl)).timeout(Duration.ofSeconds(30))
                    .header("User-Agent", "Karma-NeoForge-UpdateChecker").GET().build(),
                    () -> HttpResponse.BodyHandlers.ofFile(sFile), cancelFlag);
            if (sResp.statusCode() != 200) throw new IOException("Signature HTTP " + sResp.statusCode());
            if (!isAllowedDownloadUrl(sResp.uri().toString())) throw new IOException("Disallowed signature redirect: " + sResp.uri());

            byte[] sigRaw = Files.readAllBytes(sFile);
            byte[] sigBytes;
            if (sigRaw.length == 64) {
                sigBytes = sigRaw;
            } else {
                String txt = new String(sigRaw, StandardCharsets.UTF_8);
                if (!txt.isEmpty() && txt.charAt(0) == '\uFEFF') txt = txt.substring(1);
                String clean = txt.replaceAll("\\s+", "");
                Base64.Decoder dec = (clean.indexOf('-') >= 0 || clean.indexOf('_') >= 0) ? Base64.getUrlDecoder() : Base64.getDecoder();
                sigBytes = dec.decode(clean);
            }
            if (!KarmaSignature.verifyFile(mFile, sigBytes, key)) {
                throw new IOException("Ed25519 signature verification failed for karma-manifest.json");
            }
            return parseAndValidateManifest(mFile, release);
        } finally {
            Files.deleteIfExists(mFile);
            Files.deleteIfExists(sFile);
        }
    }

    private static Map<String, ManifestAsset> parseAndValidateManifest(Path manifestFile, JsonObject release) throws IOException {
        String text = Files.readString(manifestFile, StandardCharsets.UTF_8);
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') text = text.substring(1);
        JsonObject root;
        try {
            root = JsonParser.parseString(text).getAsJsonObject();
        } catch (RuntimeException e) {
            throw new IOException("Malformed karma-manifest.json: " + e.getMessage(), e);
        }
        if (root.has("version") && root.get("version").isJsonPrimitive()
                && release != null && release.has("tag_name") && release.get("tag_name").isJsonPrimitive()) {
            String mVer = stripTagPrefix(root.get("version").getAsString());
            String rVer = stripTagPrefix(release.get("tag_name").getAsString());
            if (!mVer.isEmpty() && !rVer.isEmpty() && !mVer.equals(rVer)) {
                throw new IOException("Manifest version mismatch: " + mVer + " != " + rVer);
            }
        }
        Map<String, ManifestAsset> out = new LinkedHashMap<>();
        if (root.has("assets")) {
            JsonElement assetsEl = root.get("assets");
            if (assetsEl.isJsonObject()) {
                for (var entry : assetsEl.getAsJsonObject().entrySet()) {
                    ManifestAsset parsed = parseManifestAssetEntry(entry.getValue());
                    if (parsed != null) out.put(entry.getKey(), parsed);
                }
            } else if (assetsEl.isJsonArray()) {
                for (JsonElement el : assetsEl.getAsJsonArray()) {
                    if (!el.isJsonObject()) continue;
                    JsonObject obj = el.getAsJsonObject();
                    if (!obj.has("name") || !obj.get("name").isJsonPrimitive()) continue;
                    ManifestAsset parsed = parseManifestAssetEntry(obj);
                    if (parsed != null) out.put(obj.get("name").getAsString(), parsed);
                }
            }
        }
        if (out.isEmpty()) {
            throw new IOException("Signed karma-manifest.json contains no asset digests");
        }
        return Collections.unmodifiableMap(out);
    }

    private static ManifestAsset parseManifestAssetEntry(JsonElement el) {
        if (el.isJsonPrimitive()) {
            String norm = normalizeDigest(el.getAsString());
            return norm != null ? new ManifestAsset(norm, -1L) : null;
        }
        if (!el.isJsonObject()) return null;
        JsonObject obj = el.getAsJsonObject();
        String rawDigest = null;
        if (obj.has("sha256") && obj.get("sha256").isJsonPrimitive()) rawDigest = obj.get("sha256").getAsString();
        else if (obj.has("digest") && obj.get("digest").isJsonPrimitive()) rawDigest = obj.get("digest").getAsString();
        String norm = normalizeDigest(rawDigest);
        if (norm == null) return null;
        long size = (obj.has("size") && obj.get("size").isJsonPrimitive()) ? obj.get("size").getAsLong() : -1L;
        return new ManifestAsset(norm, size);
    }

    private static String normalizeDigest(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (!s.startsWith("sha256:")) s = "sha256:" + s;
        return s.matches("sha256:[0-9a-f]{64}") ? s : null;
    }

    private static String stripTagPrefix(String v) {
        String s = v == null ? "" : v.trim();
        if (s.startsWith("v") || s.startsWith("V")) s = s.substring(1);
        return s;
    }

    private static void enforceManifestAsset(Map<String, ManifestAsset> manifest, String assetName, String digest, long size) throws IOException {
        if (manifest == null) return;
        ManifestAsset expected = manifest.get(assetName);
        if (expected == null) {
            throw new IOException("Asset missing from signed karma-manifest.json: " + assetName);
        }
        if (!expected.digest().equalsIgnoreCase(digest)) {
            throw new IOException("Asset digest mismatch vs signed karma-manifest.json: " + assetName);
        }
        if (expected.size() > 0 && expected.size() != size) {
            throw new IOException("Asset size mismatch vs signed karma-manifest.json: " + assetName);
        }
    }

    /**
     * Extracts bundled karma-maven jars (earlydisplay & modlauncher) from the verified installer jar
     * into stageDir (never overwriting live open JARs on a running JVM).
     * Returns a map of (stagedSourceFile -> targetDestinationFile) only for jars that differ or are missing.
     */
    public static Map<Path, Path> stageBundledKarmaJars(Path installerJar, Path stageDir, Iterable<Path> libraryBases) throws Exception {
        Map<Path, Path> stagedOps = new LinkedHashMap<>();
        if (installerJar == null || !Files.isRegularFile(installerJar)) return stagedOps;
        Files.createDirectories(stageDir);
        try (ZipFile zip = new ZipFile(installerJar.toFile())) {
            int idx = 0;
            for (String rel : new String[] { EARLYDISPLAY_REL, MODLAUNCHER_REL }) {
                ZipEntry entry = zip.getEntry("maven/" + rel);
                if (entry == null) continue;
                String fileName = Path.of(rel).getFileName().toString();
                Path extracted = stageDir.resolve(fileName);
                Path tmp = Files.createTempFile(stageDir, "karma-stage-", ".tmp");
                try (InputStream in = zip.getInputStream(entry)) {
                    Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
                    moveReplace(tmp, extracted);
                } finally {
                    Files.deleteIfExists(tmp);
                }
                String extractedHash = sha256Hex(extracted);
                for (Path base : libraryBases) {
                    Path dst = base.resolve(rel);
                    if (Files.isRegularFile(dst) && extractedHash.equals(sha256Hex(dst))) {
                        continue;
                    }
                    Path perTarget = stageDir.resolve((idx++) + "-" + fileName);
                    Files.copy(extracted, perTarget, StandardCopyOption.REPLACE_EXISTING);
                    stagedOps.put(perTarget, dst);
                }
            }
        }
        return stagedOps;
    }

    public static void fetch(HttpClient client, JsonObject release, String url, Path target, String version, Path base, String current, Progress progress) throws Exception {
        fetch(client, release, url, target, version, base, current, progress, new AtomicBoolean(false), null);
    }

    public static void fetch(HttpClient client, JsonObject release, String url, Path target, String version, Path base, String current, Progress progress, AtomicBoolean cancelFlag) throws Exception {
        fetch(client, release, url, target, version, base, current, progress, cancelFlag, null);
    }

    public static void fetch(HttpClient client, JsonObject release, String url, Path target, String version, Path base, String current,
            Progress progress, AtomicBoolean cancelFlag, Map<String, ManifestAsset> verifiedManifest) throws Exception {
        String name = target.getFileName().toString();
        if (!isAllowedDownloadUrl(url)) throw new IOException("URL not allowed: " + url);
        for (var element : release.getAsJsonArray("assets")) {
            var asset = element.getAsJsonObject();
            if (!name.equals(asset.get("name").getAsString()) || !url.equals(asset.get("browser_download_url").getAsString())) continue;
            if (!hasDigest(asset)) throw new IOException("Missing asset digest");
            String digest = asset.get("digest").getAsString();
            long size = asset.get("size").getAsLong();
            enforceManifestAsset(verifiedManifest, name, digest, size);
            Path tmp = target.resolveSibling(name + ".part");
            Path tmpMeta = target.resolveSibling(name + ".part.meta");
            boolean downloadedFull = false;
            try {
                if (base != null && Files.isRegularFile(base)) {
                    String wanted = name + ".from-" + current + ".kdl";
                    JsonObject delta = findAsset(release, wanted);
                    if (delta != null && hasDigest(delta)) {
                        String deltaUrl = delta.get("browser_download_url").getAsString();
                        long deltaSize = delta.get("size").getAsLong();
                        String deltaDigest = delta.get("digest").getAsString();
                        if (isAllowedDownloadUrl(deltaUrl) && deltaSize > 0 && deltaSize < size) {
                            boolean manifestAllowsDelta = verifiedManifest == null || verifiedManifest.containsKey(wanted);
                            if (manifestAllowsDelta) {
                                Path patch = Files.createTempFile(target.getParent(), "karma-", ".kdl");
                                Path patchMeta = patch.resolveSibling(patch.getFileName().toString() + ".meta");
                                Path patched = Files.createTempFile(target.getParent(), "karma-patched-", ".jar");
                                try {
                                    enforceManifestAsset(verifiedManifest, wanted, deltaDigest, deltaSize);
                                    checkCancelled(cancelFlag);
                                    long saved = size - deltaSize;
                                    progress.updateStats("delta", "Загрузка дельты " + name, 0f, 0L, deltaSize, 0L, saved);
                                    downloadResumable(client, deltaUrl, patch, deltaSize, deltaDigest, cancelFlag,
                                            (done, total, bps) -> progress.updateStats("delta", "Загрузка дельты " + name,
                                                    total > 0 ? Math.min(0.75f, 0.75f * done / total) : 0f, done, total, bps, saved));
                                    verifySha256(patch, deltaDigest);
                                    checkCancelled(cancelFlag);
                                    progress.updateStats("apply", "Применение дельты " + name, 0.75f, deltaSize, deltaSize, 0L, saved);
                                    KarmaDelta.apply(base, patch, patched, size,
                                            f -> progress.updateStats("apply", "Применение дельты " + name, (float) (0.75 + 0.25 * f), deltaSize, deltaSize, 0L, saved));
                                    verify(patched, digest, size, version, name.endsWith("-installer.jar"));
                                    moveReplace(patched, target);
                                    Files.deleteIfExists(tmp);
                                    Files.deleteIfExists(tmpMeta);
                                    return;
                                } catch (CancellationException ce) {
                                    throw ce;
                                } catch (IOException | RuntimeException | LinkageError invalid) {
                                    System.err.println("Karma delta unavailable, using full jar: " + invalid);
                                } finally {
                                    Files.deleteIfExists(patch);
                                    Files.deleteIfExists(patchMeta);
                                    Files.deleteIfExists(patched);
                                }
                            }
                        }
                    }
                    // Delta chains only run when unsigned manifest mode is active OR final asset is already manifest-verified.
                    if (verifiedManifest == null && tryDeltaChain(client, release, name, target, version, base, current, size, progress, cancelFlag)) {
                        Files.deleteIfExists(tmp);
                        Files.deleteIfExists(tmpMeta);
                        return;
                    }
                }
                checkCancelled(cancelFlag);
                progress.updateStats("download", "Загрузка " + name, 0f, 0L, size, 0L, 0L);
                downloadResumable(client, url, tmp, size, digest, cancelFlag,
                        (done, total, bps) -> progress.updateStats("download", "Загрузка " + name,
                                total > 0 ? Math.min(1f, (float) done / total) : 0f, done, total, bps, 0L));
                downloadedFull = true;
                verify(tmp, digest, size, version, name.endsWith("-installer.jar"));
                moveReplace(tmp, target);
                Files.deleteIfExists(tmpMeta);
                return;
            } catch (CancellationException ce) {
                throw ce;
            } catch (Exception e) {
                // Keep .part only on transient network IO errors during transfer so Retry can resume via HTTP Range.
                // Always wipe completed .part files that failed integrity/zip verification to prevent retry deadlock.
                if (downloadedFull || !(e instanceof IOException)) {
                    Files.deleteIfExists(tmp);
                    Files.deleteIfExists(tmpMeta);
                }
                throw e;
            }
        }
        throw new IOException("Unknown release asset");
    }

    @FunctionalInterface
    private interface TransferCallback {
        void onProgress(long done, long total, long bytesPerSec);
    }

    private static void downloadResumable(HttpClient client, String url, Path partFile, long expectedSize, String expectedDigest,
            AtomicBoolean cancelFlag, TransferCallback cb) throws Exception {
        Path metaFile = partFile.resolveSibling(partFile.getFileName().toString() + ".meta");
        IOException lastIo = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            checkCancelled(cancelFlag);
            long existing = 0L;
            String storedEtag = null;
            if (Files.isRegularFile(partFile) && Files.isRegularFile(metaFile)) {
                List<String> lines = Files.readAllLines(metaFile, StandardCharsets.UTF_8);
                if (lines.size() >= 2 && url.equals(lines.get(0)) && expectedDigest.equals(lines.get(1))) {
                    long sz = Files.size(partFile);
                    if (sz == expectedSize) {
                        cb.onProgress(sz, expectedSize, 0L);
                        return;
                    }
                    if (sz > 0 && sz < expectedSize) {
                        existing = sz;
                        if (lines.size() >= 3 && !lines.get(2).isBlank()) storedEtag = lines.get(2);
                    }
                }
            }
            if (existing == 0L) {
                Files.deleteIfExists(partFile);
                Files.writeString(metaFile, url + "\n" + expectedDigest + "\n\n", StandardCharsets.UTF_8);
            }

            HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMinutes(3))
                    .header("User-Agent", "Karma-NeoForge-UpdateChecker")
                    .GET();
            if (existing > 0L) {
                rb.header("Range", "bytes=" + existing + "-");
                if (storedEtag != null) rb.header("If-Range", storedEtag);
            }

            final long resumeFrom = existing;
            final long startNs = System.nanoTime();
            final AtomicBoolean rangeMismatch = new AtomicBoolean(false);
            try {
                HttpResponse<Void> resp = sendWithRedirects(client, rb.build(), () -> info -> {
                    int st = info.statusCode();
                    if (isRedirect(st)) {
                        return HttpResponse.BodySubscribers.replacing(null);
                    }
                    if (st != 200 && st != 206) {
                        return HttpResponse.BodySubscribers.replacing(null);
                    }
                    boolean append = false;
                    if (st == 206 && resumeFrom > 0L) {
                        String cr = info.headers().firstValue("content-range").orElse("");
                        if (isValidContentRange(cr, resumeFrom, expectedSize)) {
                            append = true;
                        } else {
                            rangeMismatch.set(true);
                            return HttpResponse.BodySubscribers.replacing(null);
                        }
                    } else if (st == 206 && resumeFrom == 0L) {
                        rangeMismatch.set(true);
                        return HttpResponse.BodySubscribers.replacing(null);
                    }
                    String headerEtag = info.headers().firstValue("etag").orElse("");
                    try {
                        Files.writeString(metaFile, url + "\n" + expectedDigest + "\n" + headerEtag + "\n", StandardCharsets.UTF_8);
                    } catch (IOException ignored) {}
                    long baseBytes = append ? resumeFrom : 0L;
                    return new CountingBodySubscriber(partFile, expectedSize, baseBytes, append, cancelFlag, startNs, cb);
                }, cancelFlag);

                int code = resp.statusCode();
                if (!isAllowedDownloadUrl(resp.uri().toString())) {
                    Files.deleteIfExists(partFile);
                    Files.deleteIfExists(metaFile);
                    throw new IOException("Disallowed download redirect: " + resp.uri());
                }
                if (rangeMismatch.get() || (code == 416 && resumeFrom > 0L)) {
                    Files.deleteIfExists(partFile);
                    Files.deleteIfExists(metaFile);
                    if (attempt < 3) continue;
                    throw new IOException("Invalid HTTP Range response (" + code + ")");
                }
                if (code == 429 || code == 502 || code == 503 || code == 504) {
                    lastIo = new IOException("HTTP " + code);
                    if (attempt < 3) {
                        Thread.sleep(parseRetryAfterMs(resp, attempt));
                        continue;
                    }
                    throw lastIo;
                }
                if (code != 200 && code != 206) {
                    throw new IOException("HTTP " + code);
                }
                return;
            } catch (javax.net.ssl.SSLException fatal) {
                throw fatal;
            } catch (CancellationException ce) {
                throw ce;
            } catch (IOException io) {
                lastIo = io;
                if (attempt < 3) {
                    Thread.sleep(350L * attempt * attempt);
                }
            }
        }
        throw lastIo != null ? lastIo : new IOException("Download failed");
    }

    private static boolean isValidContentRange(String header, long expectedStart, long expectedTotal) {
        if (header == null || header.isBlank()) return false;
        Matcher m = CONTENT_RANGE_PATTERN.matcher(header.trim());
        if (!m.matches()) return false;
        try {
            long start = Long.parseLong(m.group(1));
            long end = Long.parseLong(m.group(2));
            if (start != expectedStart || end < start) return false;
            String totalStr = m.group(3);
            if (!"*".equals(totalStr)) {
                long total = Long.parseLong(totalStr);
                if (total != expectedTotal) return false;
            }
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    public static void moveReplace(Path src, Path dst) throws IOException {
        try {
            Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void checkCancelled(AtomicBoolean cancelFlag) {
        if (cancelFlag != null && cancelFlag.get()) {
            throw new CancellationException("Download cancelled");
        }
    }

    /**
     * Walks intermediate releases (skipping missing/yanked patch numbers) to build a delta chain
     * when total delta size is smaller than the full jar.
     */
    private static boolean tryDeltaChain(HttpClient client, JsonObject latestRelease, String name, Path target, String version,
            Path base, String current, long fullSize, Progress progress, AtomicBoolean cancelFlag) {
        try {
            String[] curParts = current.split("\\.");
            String[] tgtParts = version.split("\\.");
            if (curParts.length != 3 || tgtParts.length != 3 || !curParts[0].equals(tgtParts[0]) || !curParts[1].equals(tgtParts[1])) return false;
            int cur = Integer.parseInt(curParts[2]);
            int tgt = Integer.parseInt(tgtParts[2]);
            if (tgt <= cur || tgt - cur > MAX_CHAIN_STEPS * 3 || tgt - cur < 2) return false;
            String prefix = curParts[0] + "." + curParts[1] + ".";

            List<JsonObject> stepDeltas = new ArrayList<>();
            List<JsonObject> stepFulls = new ArrayList<>();
            List<String> stepVersions = new ArrayList<>();
            long totalDelta = 0;
            String prev = current;
            int steps = 0;
            for (int n = cur + 1; n <= tgt; n++) {
                checkCancelled(cancelFlag);
                String v = prefix + n;
                JsonObject rel = v.equals(version) ? latestRelease : fetchRelease(client, v, latestRelease);
                if (rel == null || !rel.has("assets") || !rel.get("assets").isJsonArray()) continue;
                String fullName = name.replace(version, v);
                JsonObject full = findAsset(rel, fullName);
                JsonObject delta = findAsset(rel, fullName + ".from-" + prev + ".kdl");
                if (full == null || delta == null || !hasDigest(full) || !hasDigest(delta)) continue;
                long deltaSize = delta.get("size").getAsLong();
                String deltaUrl = delta.get("browser_download_url").getAsString();
                if (deltaSize <= 0 || !isAllowedDownloadUrl(deltaUrl)) continue;
                totalDelta += deltaSize;
                stepFulls.add(full);
                stepDeltas.add(delta);
                stepVersions.add(v);
                prev = v;
                if (++steps > MAX_CHAIN_STEPS) return false;
            }
            if (stepVersions.isEmpty() || !version.equals(stepVersions.get(stepVersions.size() - 1)) || totalDelta >= fullSize) {
                return false;
            }

            Path curJar = Files.createTempFile(target.getParent(), "karma-chain-", ".jar");
            try {
                Files.copy(base, curJar, StandardCopyOption.REPLACE_EXISTING);
                long done = 0;
                long saved = fullSize - totalDelta;
                for (int i = 0; i < stepVersions.size(); i++) {
                    checkCancelled(cancelFlag);
                    String v = stepVersions.get(i);
                    String prevVer = i == 0 ? current : stepVersions.get(i - 1);
                    JsonObject full = stepFulls.get(i);
                    JsonObject delta = stepDeltas.get(i);
                    long deltaSize = delta.get("size").getAsLong();
                    long stepFullSize = full.get("size").getAsLong();
                    String digest = full.get("digest").getAsString();
                    String deltaDigest = delta.get("digest").getAsString();
                    String deltaUrl = delta.get("browser_download_url").getAsString();
                    String label = "Дельта " + prevVer + " → " + v;
                    Path patch = Files.createTempFile(target.getParent(), "karma-", ".kdl");
                    Path patchMeta = patch.resolveSibling(patch.getFileName().toString() + ".meta");
                    Path nextJar = Files.createTempFile(target.getParent(), "karma-chain-", ".jar");
                    try {
                        long baseDone = done;
                        long total = totalDelta;
                        downloadResumable(client, deltaUrl, patch, deltaSize, deltaDigest, cancelFlag,
                                (curDone, curTotal, bps) -> progress.updateStats("delta", label,
                                        (float) ((baseDone + curDone * 0.75) / total), baseDone + curDone, total, bps, saved));
                        verifySha256(patch, deltaDigest);
                        checkCancelled(cancelFlag);
                        KarmaDelta.apply(curJar, patch, nextJar, stepFullSize,
                                f -> progress.updateStats("apply", label,
                                        (float) ((baseDone + (0.75 + 0.25 * f) * deltaSize) / total),
                                        baseDone + deltaSize, total, 0L, saved));
                        verify(nextJar, digest, stepFullSize, v, name.endsWith("-installer.jar"));
                        moveReplace(nextJar, curJar);
                        done += deltaSize;
                    } finally {
                        Files.deleteIfExists(patch);
                        Files.deleteIfExists(patchMeta);
                        Files.deleteIfExists(nextJar);
                    }
                }
                JsonObject finalAsset = findAsset(latestRelease, name);
                if (finalAsset == null || !hasDigest(finalAsset)) return false;
                verify(curJar, finalAsset.get("digest").getAsString(), finalAsset.get("size").getAsLong(), version, name.endsWith("-installer.jar"));
                moveReplace(curJar, target);
                return true;
            } finally {
                Files.deleteIfExists(curJar);
            }
        } catch (CancellationException ce) {
            throw ce;
        } catch (Exception | LinkageError invalid) {
            System.err.println("Karma delta chain unavailable, using full jar: " + invalid);
            return false;
        }
    }

    private static JsonObject fetchRelease(HttpClient client, String version, JsonObject latestRelease) {
        String key = releasesBase(latestRelease) + version;
        long now = System.currentTimeMillis();
        CachedRelease cached = RELEASE_CACHE.get(key);
        if (cached != null && now < cached.expiresAtMs()) {
            return cached.json();
        }
        try {
            HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(key))
                    .timeout(Duration.ofSeconds(10))
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "Karma-NeoForge-UpdateChecker");
            if (cached != null && cached.etag() != null && !cached.etag().isBlank()) {
                rb.header("If-None-Match", cached.etag());
            }
            HttpResponse<String> resp = sendWithRetry(client, rb.GET().build(), HttpResponse.BodyHandlers::ofString);
            if (resp.statusCode() == 304 && cached != null) {
                RELEASE_CACHE.put(key, new CachedRelease(cached.json(), now + RELEASE_CACHE_TTL_MS, cached.etag()));
                return cached.json();
            }
            if (resp.statusCode() != 200) return null;
            JsonObject parsed = JsonParser.parseString(resp.body()).getAsJsonObject();
            String etag = resp.headers().firstValue("etag").orElse("");
            if (RELEASE_CACHE.size() > 64) {
                RELEASE_CACHE.entrySet().removeIf(e -> now >= e.getValue().expiresAtMs());
            }
            RELEASE_CACHE.put(key, new CachedRelease(parsed, now + RELEASE_CACHE_TTL_MS, etag));
            return parsed;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    public static <T> HttpResponse<T> sendWithRetry(HttpClient client, HttpRequest request, Supplier<HttpResponse.BodyHandler<T>> handler)
            throws IOException, InterruptedException {
        return sendWithRetry(client, request, handler, null);
    }

    public static <T> HttpResponse<T> sendWithRetry(HttpClient client, HttpRequest request, Supplier<HttpResponse.BodyHandler<T>> handler, AtomicBoolean cancelFlag)
            throws IOException, InterruptedException {
        IOException last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            checkCancelled(cancelFlag);
            try {
                HttpResponse<T> resp = sendWithRedirects(client, request, handler, cancelFlag);
                int code = resp.statusCode();
                if (attempt < 3 && (code == 429 || code == 502 || code == 503 || code == 504)) {
                    long waitMs = parseRetryAfterMs(resp, attempt);
                    Thread.sleep(waitMs);
                    continue;
                }
                return resp;
            } catch (javax.net.ssl.SSLException fatal) {
                throw fatal;
            } catch (IOException e) {
                last = e;
                if (attempt < 3) {
                    Thread.sleep(350L * attempt * attempt);
                }
            }
        }
        throw last;
    }

    private static <T> HttpResponse<T> sendWithRedirects(HttpClient client, HttpRequest initial,
            Supplier<HttpResponse.BodyHandler<T>> handlerSupplier, AtomicBoolean cancelFlag) throws IOException, InterruptedException {
        HttpRequest current = initial;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            checkCancelled(cancelFlag);
            if (!isAllowedDownloadUrl(current.uri().toString())) {
                throw new IOException("Disallowed URL host: " + current.uri());
            }
            final HttpResponse.BodyHandler<T> inner = handlerSupplier.get();
            HttpResponse<T> resp = client.send(current, info -> {
                if (isRedirect(info.statusCode())) {
                    return HttpResponse.BodySubscribers.replacing(null);
                }
                return inner.apply(info);
            });
            if (!isRedirect(resp.statusCode())) {
                if (!isAllowedDownloadUrl(resp.uri().toString())) {
                    throw new IOException("Disallowed redirect target: " + resp.uri());
                }
                return resp;
            }
            if (hop == MAX_REDIRECTS) {
                throw new IOException("Too many redirects from " + initial.uri());
            }
            String location = resp.headers().firstValue("location").orElse(null);
            if (location == null || location.isBlank()) {
                return resp;
            }
            URI nextUri = current.uri().resolve(location);
            if (!isAllowedDownloadUrl(nextUri.toString())) {
                throw new IOException("Blocked redirect to disallowed host: " + nextUri);
            }
            String nextMethod = resp.statusCode() == 303 ? "GET" : current.method();
            HttpRequest.Builder nb = HttpRequest.newBuilder(nextUri);
            current.timeout().ifPresent(nb::timeout);
            current.headers().map().forEach((k, vs) -> {
                if (!k.equalsIgnoreCase("host") && !k.equalsIgnoreCase("authorization")) {
                    for (String v : vs) nb.header(k, v);
                }
            });
            nb.method(nextMethod, "GET".equalsIgnoreCase(nextMethod) || "HEAD".equalsIgnoreCase(nextMethod)
                    ? HttpRequest.BodyPublishers.noBody()
                    : current.bodyPublisher().orElse(HttpRequest.BodyPublishers.noBody()));
            current = nb.build();
        }
        throw new IOException("Too many redirects from " + initial.uri());
    }

    private static boolean isRedirect(int code) {
        return code == 301 || code == 302 || code == 303 || code == 307 || code == 308;
    }

    private static long parseRetryAfterMs(HttpResponse<?> resp, int attempt) {
        String ra = resp.headers().firstValue("retry-after").orElse("");
        if (!ra.isBlank()) {
            try {
                long secs = Long.parseLong(ra.trim());
                return Math.max(500L, Math.min(10_000L, secs * 1000L));
            } catch (NumberFormatException ignored) {}
        }
        return 600L * attempt * attempt;
    }

    private static String releasesBase(JsonObject release) {
        String url = release.has("url") && release.get("url").isJsonPrimitive() ? release.get("url").getAsString() : "";
        int idx = url.indexOf("/releases/");
        if (idx > 0) return url.substring(0, idx) + "/releases/tags/v";
        return "https://api.github.com/repos/leftymods/Karma-NeoForge/releases/tags/v";
    }

    private static JsonObject findAsset(JsonObject release, String name) {
        if (release == null || !release.has("assets") || !release.get("assets").isJsonArray()) return null;
        for (JsonElement el : release.getAsJsonArray("assets")) {
            if (!el.isJsonObject()) continue;
            JsonObject a = el.getAsJsonObject();
            if (a.has("name") && a.get("name").isJsonPrimitive() && name.equals(a.get("name").getAsString())) return a;
        }
        return null;
    }

    private static boolean hasDigest(JsonObject asset) {
        return asset != null && asset.has("digest") && asset.get("digest").isJsonPrimitive() && asset.get("digest").getAsString().startsWith("sha256:");
    }

    /** Counts received bytes + accurate resumed transfer speed and supports cooperative cancellation + Range append. */
    private static final class CountingBodySubscriber implements HttpResponse.BodySubscriber<Void> {
        private final HttpResponse.BodySubscriber<Void> delegate;
        private final long expected;
        private final long baseBytes;
        private final AtomicBoolean cancelFlag;
        private final long startNs;
        private final TransferCallback callback;
        private long received;
        private long lastReportMs;
        private Flow.Subscription subscription;

        CountingBodySubscriber(Path file, long expected, long baseBytes, boolean append, AtomicBoolean cancelFlag, long startNs, TransferCallback callback) {
            var opts = append
                    ? new StandardOpenOption[] { StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND }
                    : new StandardOpenOption[] { StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING };
            this.delegate = HttpResponse.BodySubscribers.mapping(HttpResponse.BodySubscribers.ofFile(file, opts), path -> null);
            this.expected = expected;
            this.baseBytes = baseBytes;
            this.received = baseBytes;
            this.cancelFlag = cancelFlag;
            this.startNs = startNs;
            this.callback = callback;
        }

        @Override
        public CompletionStage<Void> getBody() {
            return delegate.getBody();
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            delegate.onSubscribe(subscription);
        }

        @Override
        public void onNext(List<ByteBuffer> item) {
            if (cancelFlag != null && cancelFlag.get()) {
                if (subscription != null) subscription.cancel();
                delegate.onError(new CancellationException("Download cancelled"));
                return;
            }
            for (ByteBuffer buffer : item) received += buffer.remaining();
            long nowMs = System.currentTimeMillis();
            if (nowMs - lastReportMs >= 80L || (expected > 0 && received >= expected)) {
                lastReportMs = nowMs;
                double elapsedSec = Math.max(0.05, (System.nanoTime() - startNs) / 1e9);
                long delta = Math.max(0L, received - baseBytes);
                long bps = (long) (delta / elapsedSec);
                callback.onProgress(received, expected, bps);
            }
            delegate.onNext(item);
        }

        @Override
        public void onError(Throwable throwable) {
            delegate.onError(throwable);
        }

        @Override
        public void onComplete() {
            double elapsedSec = Math.max(0.05, (System.nanoTime() - startNs) / 1e9);
            long delta = Math.max(0L, received - baseBytes);
            long bps = (long) (delta / elapsedSec);
            callback.onProgress(received, expected, bps);
            delegate.onComplete();
        }
    }
}
