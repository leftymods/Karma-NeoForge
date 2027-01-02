/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */
package net.neoforged.neoforge.internal;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.math.BigDecimal;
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
import java.util.HashSet;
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
    private static final int MAX_SUBRANGE_CHUNKS = 64;
    private static final long MAX_MANIFEST_BYTES = 1024L * 1024L;
    private static final long MAX_SIG_BYTES = 4096L;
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
        if (manifestAsset.has("size") && manifestAsset.get("size").isJsonPrimitive()) {
            long mDeclared = manifestAsset.get("size").getAsLong();
            if (mDeclared <= 0 || mDeclared > MAX_MANIFEST_BYTES) {
                throw new IOException("Manifest asset size out of bounds: " + mDeclared);
            }
        }
        if (sigAsset.has("size") && sigAsset.get("size").isJsonPrimitive()) {
            long sDeclared = sigAsset.get("size").getAsLong();
            if (sDeclared <= 0 || sDeclared > MAX_SIG_BYTES) {
                throw new IOException("Signature asset size out of bounds: " + sDeclared);
            }
        }
        Path mFile = Files.createTempFile(workDir, "karma-manifest-", ".json");
        try {
            byte[] manifestBytes = downloadCapped(client, mUrl, MAX_MANIFEST_BYTES, cancelFlag, "Manifest");
            byte[] sigRaw = downloadCapped(client, sUrl, MAX_SIG_BYTES, cancelFlag, "Signature");
            Files.write(mFile, manifestBytes);

            byte[] sigBytes;
            if (sigRaw.length == 64) {
                sigBytes = sigRaw;
            } else {
                String txt = new String(sigRaw, StandardCharsets.UTF_8);
                if (!txt.isEmpty() && txt.charAt(0) == '\uFEFF') txt = txt.substring(1);
                String clean = txt.replaceAll("\\s+", "");
                Base64.Decoder dec = (clean.indexOf('-') >= 0 || clean.indexOf('_') >= 0) ? Base64.getUrlDecoder() : Base64.getDecoder();
                try {
                    sigBytes = dec.decode(clean);
                } catch (IllegalArgumentException e) {
                    throw new IOException("Malformed Base64 Ed25519 signature", e);
                }
            }
            if (sigBytes.length != 64) {
                throw new IOException("Invalid Ed25519 signature length: " + sigBytes.length);
            }
            if (!KarmaSignature.verifyFile(mFile, sigBytes, key)) {
                throw new IOException("Ed25519 signature verification failed for karma-manifest.json");
            }
            return parseAndValidateManifest(mFile, release);
        } finally {
            Files.deleteIfExists(mFile);
        }
    }

    private static byte[] downloadCapped(HttpClient client, String url, long maxBytes, AtomicBoolean cancelFlag, String label) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("User-Agent", "Karma-NeoForge-UpdateChecker")
                .GET().build();
        HttpResponse<byte[]> resp = sendWithRetry(client, req, () -> info -> {
            if (isRedirect(info.statusCode()) || info.statusCode() != 200) {
                return HttpResponse.BodySubscribers.replacing(new byte[0]);
            }
            var cl = info.headers().firstValue("content-length");
            if (cl.isPresent()) {
                try {
                    long len = Long.parseLong(cl.get().trim());
                    if (len > maxBytes) {
                        var failed = new CappedByteArraySubscriber(maxBytes, cancelFlag, label);
                        failed.failNow(new IOException(label + " exceeds max size: " + len));
                        return failed;
                    }
                } catch (NumberFormatException ignored) {}
            }
            return new CappedByteArraySubscriber(maxBytes, cancelFlag, label);
        }, cancelFlag);
        if (resp.statusCode() != 200) throw new IOException(label + " HTTP " + resp.statusCode());
        if (!isAllowedDownloadUrl(resp.uri().toString())) throw new IOException("Disallowed " + label.toLowerCase(Locale.ROOT) + " redirect: " + resp.uri());
        byte[] body = resp.body();
        if (body == null || body.length == 0) throw new IOException(label + " response is empty");
        if (body.length > maxBytes) throw new IOException(label + " exceeds max size: " + body.length);
        return body;
    }

    private static Map<String, ManifestAsset> parseAndValidateManifest(Path manifestFile, JsonObject release) throws IOException {
        if (Files.size(manifestFile) > MAX_MANIFEST_BYTES) {
            throw new IOException("karma-manifest.json exceeds max size: " + Files.size(manifestFile));
        }
        String text = Files.readString(manifestFile, StandardCharsets.UTF_8);
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') text = text.substring(1);
        String manifestVersion = null;
        Map<String, ManifestAsset> out = new LinkedHashMap<>();
        Set<String> topKeys = new HashSet<>();
        try (JsonReader reader = new JsonReader(new StringReader(text))) {
            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                throw new IOException("karma-manifest.json root must be an object");
            }
            reader.beginObject();
            while (reader.hasNext()) {
                String key = reader.nextName();
                if (!topKeys.add(key)) {
                    throw new IOException("Duplicate top-level key in karma-manifest.json: " + key);
                }
                if ("version".equals(key)) {
                    if (reader.peek() != JsonToken.STRING) {
                        throw new IOException("karma-manifest.json version must be a string");
                    }
                    manifestVersion = stripTagPrefix(reader.nextString());
                } else if ("assets".equals(key)) {
                    JsonToken tok = reader.peek();
                    if (tok == JsonToken.BEGIN_OBJECT) {
                        reader.beginObject();
                        while (reader.hasNext()) {
                            String assetName = reader.nextName();
                            if (assetName.isBlank()) throw new IOException("Empty asset name in karma-manifest.json");
                            if (out.containsKey(assetName)) {
                                throw new IOException("Duplicate asset name in karma-manifest.json: " + assetName);
                            }
                            out.put(assetName, readManifestAssetEntry(reader, assetName));
                        }
                        reader.endObject();
                    } else if (tok == JsonToken.BEGIN_ARRAY) {
                        reader.beginArray();
                        while (reader.hasNext()) {
                            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                                throw new IOException("Manifest assets array entry must be an object");
                            }
                            String assetName = null;
                            String rawDigest = null;
                            Long parsedSize = null;
                            Set<String> entryKeys = new HashSet<>();
                            reader.beginObject();
                            while (reader.hasNext()) {
                                String ek = reader.nextName();
                                if (!entryKeys.add(ek)) {
                                    throw new IOException("Duplicate field '" + ek + "' in manifest asset entry");
                                }
                                if ("name".equals(ek)) {
                                    if (reader.peek() != JsonToken.STRING) throw new IOException("Manifest asset name must be a string");
                                    assetName = reader.nextString();
                                } else if ("sha256".equals(ek) || "digest".equals(ek)) {
                                    if (reader.peek() != JsonToken.STRING) throw new IOException("Manifest asset digest must be a string");
                                    rawDigest = reader.nextString();
                                } else if ("size".equals(ek)) {
                                    parsedSize = readStrictPositiveLong(reader, assetName != null ? assetName : "<array-entry>");
                                } else {
                                    reader.skipValue();
                                }
                            }
                            reader.endObject();
                            if (assetName == null || assetName.isBlank()) {
                                throw new IOException("Manifest asset entry missing name");
                            }
                            if (out.containsKey(assetName)) {
                                throw new IOException("Duplicate asset name in karma-manifest.json: " + assetName);
                            }
                            String norm = normalizeDigest(rawDigest);
                            if (norm == null) throw new IOException("Invalid digest for manifest asset: " + assetName);
                            if (parsedSize == null) throw new IOException("Missing positive integer size for manifest asset: " + assetName);
                            out.put(assetName, new ManifestAsset(norm, parsedSize));
                        }
                        reader.endArray();
                    } else {
                        throw new IOException("karma-manifest.json assets must be an object or array");
                    }
                } else {
                    reader.skipValue();
                }
            }
            reader.endObject();
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                throw new IOException("Trailing tokens in karma-manifest.json");
            }
        } catch (IOException io) {
            throw io;
        } catch (RuntimeException e) {
            throw new IOException("Malformed karma-manifest.json: " + e.getMessage(), e);
        }

        if (manifestVersion == null || manifestVersion.isEmpty()) {
            throw new IOException("karma-manifest.json missing non-empty version");
        }
        String releaseVersion = (release != null && release.has("tag_name") && release.get("tag_name").isJsonPrimitive())
                ? stripTagPrefix(release.get("tag_name").getAsString())
                : "";
        if (releaseVersion.isEmpty()) {
            throw new IOException("Release missing tag_name for manifest version check");
        }
        if (!manifestVersion.equals(releaseVersion)) {
            throw new IOException("Manifest version mismatch: " + manifestVersion + " != " + releaseVersion);
        }
        if (out.isEmpty()) {
            throw new IOException("Signed karma-manifest.json contains no asset digests");
        }
        return Collections.unmodifiableMap(out);
    }

    private static ManifestAsset readManifestAssetEntry(JsonReader reader, String assetName) throws IOException {
        JsonToken tok = reader.peek();
        if (tok == JsonToken.STRING) {
            String norm = normalizeDigest(reader.nextString());
            if (norm == null) throw new IOException("Invalid digest for manifest asset: " + assetName);
            return new ManifestAsset(norm, -1L);
        }
        if (tok != JsonToken.BEGIN_OBJECT) {
            throw new IOException("Invalid manifest asset entry for: " + assetName);
        }
        String rawDigest = null;
        Long parsedSize = null;
        Set<String> keys = new HashSet<>();
        reader.beginObject();
        while (reader.hasNext()) {
            String k = reader.nextName();
            if (!keys.add(k)) {
                throw new IOException("Duplicate field '" + k + "' for manifest asset: " + assetName);
            }
            if ("sha256".equals(k) || "digest".equals(k)) {
                if (reader.peek() != JsonToken.STRING) {
                    throw new IOException("Digest must be a string for manifest asset: " + assetName);
                }
                rawDigest = reader.nextString();
            } else if ("size".equals(k)) {
                parsedSize = readStrictPositiveLong(reader, assetName);
            } else {
                reader.skipValue();
            }
        }
        reader.endObject();
        String norm = normalizeDigest(rawDigest);
        if (norm == null) throw new IOException("Invalid digest for manifest asset: " + assetName);
        if (parsedSize == null) throw new IOException("Missing positive integer size for manifest asset: " + assetName);
        return new ManifestAsset(norm, parsedSize);
    }

    private static long readStrictPositiveLong(JsonReader reader, String assetName) throws IOException {
        if (reader.peek() != JsonToken.NUMBER) {
            throw new IOException("Asset size must be a positive integer for: " + assetName);
        }
        String numStr = reader.nextString();
        if (!numStr.matches("[0-9]+")) {
            throw new IOException("Asset size must be a positive integer for: " + assetName + " (got " + numStr + ")");
        }
        try {
            long val = new BigDecimal(numStr).longValueExact();
            if (val <= 0L) {
                throw new IOException("Asset size must be > 0 for: " + assetName);
            }
            return val;
        } catch (ArithmeticException e) {
            throw new IOException("Asset size overflow for: " + assetName, e);
        }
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
                    // Delta chains run in both unsigned and signed modes; the final rebuilt asset is verified against verifiedManifest.
                    if (tryDeltaChain(client, release, name, target, version, base, current, size, progress, cancelFlag, verifiedManifest)) {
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
        int attempt = 1;
        int subrangeChunks = 0;
        while (attempt <= 3) {
            checkCancelled(cancelFlag);
            long existing = 0L;
            String storedEtag = null;
            final AtomicBoolean sizeOverflow = new AtomicBoolean(false);
            try {
                if (Files.isRegularFile(partFile) && Files.isRegularFile(metaFile)) {
                    try {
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
                    } catch (IOException | RuntimeException corruptMeta) {
                        Files.deleteIfExists(partFile);
                        Files.deleteIfExists(metaFile);
                        existing = 0L;
                        storedEtag = null;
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
                final long chunkStartNs = System.nanoTime();
                final AtomicBoolean rangeMismatch = new AtomicBoolean(false);
                final long[] parsedRangeEnd = { -1L };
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
                        long end = parseValidContentRangeEnd(cr, resumeFrom, expectedSize);
                        if (end >= resumeFrom) {
                            parsedRangeEnd[0] = end;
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
                    return new CountingBodySubscriber(partFile, expectedSize, baseBytes, append, cancelFlag, sizeOverflow, chunkStartNs, cb);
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
                    if (attempt < 3) {
                        attempt++;
                        continue;
                    }
                    throw new IOException("Invalid HTTP Range response (" + code + ")");
                }
                if (code == 429 || code == 502 || code == 503 || code == 504) {
                    lastIo = new IOException("HTTP " + code);
                    if (attempt < 3) {
                        sleepCancelable(parseRetryAfterMs(resp, attempt), cancelFlag);
                        attempt++;
                        continue;
                    }
                    throw lastIo;
                }
                if (code != 200 && code != 206) {
                    throw new IOException("HTTP " + code);
                }
                long actualSize = Files.isRegularFile(partFile) ? Files.size(partFile) : 0L;
                if (actualSize > expectedSize) {
                    Files.deleteIfExists(partFile);
                    Files.deleteIfExists(metaFile);
                    throw new IOException("Download exceeded expected size: " + actualSize + " > " + expectedSize);
                }
                if (code == 206) {
                    long expectedEndExclusive = parsedRangeEnd[0] + 1L;
                    if (actualSize != expectedEndExclusive) {
                        throw new IOException("Truncated HTTP 206 range: got " + actualSize + ", expected " + expectedEndExclusive);
                    }
                    if (actualSize < expectedSize) {
                        if (actualSize <= resumeFrom || ++subrangeChunks > MAX_SUBRANGE_CHUNKS) {
                            throw new IOException("HTTP 206 sub-range made insufficient progress: " + actualSize + "/" + expectedSize);
                        }
                        attempt = 1;
                        continue;
                    }
                } else if (actualSize != expectedSize) {
                    throw new IOException("Incomplete download: got " + actualSize + ", expected " + expectedSize);
                }
                return;
            } catch (javax.net.ssl.SSLException fatal) {
                throw fatal;
            } catch (CancellationException ce) {
                throw ce;
            } catch (IOException io) {
                if (sizeOverflow.get()) {
                    Files.deleteIfExists(partFile);
                    Files.deleteIfExists(metaFile);
                    throw io;
                }
                lastIo = io;
                if (attempt < 3) {
                    sleepCancelable(350L * attempt * attempt, cancelFlag);
                }
                attempt++;
            }
        }
        throw lastIo != null ? lastIo : new IOException("Download failed");
    }

    private static long parseValidContentRangeEnd(String header, long expectedStart, long expectedTotal) {
        if (header == null || header.isBlank()) return -1L;
        Matcher m = CONTENT_RANGE_PATTERN.matcher(header.trim());
        if (!m.matches()) return -1L;
        try {
            long start = Long.parseLong(m.group(1));
            long end = Long.parseLong(m.group(2));
            if (start != expectedStart || end < start || end >= expectedTotal) return -1L;
            String totalStr = m.group(3);
            if (!"*".equals(totalStr)) {
                long total = Long.parseLong(totalStr);
                if (total != expectedTotal) return -1L;
            }
            return end;
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    private static void sleepCancelable(long millis, AtomicBoolean cancelFlag) throws InterruptedException {
        long remaining = millis;
        while (remaining > 0L) {
            checkCancelled(cancelFlag);
            long step = Math.min(50L, remaining);
            Thread.sleep(step);
            remaining -= step;
        }
        checkCancelled(cancelFlag);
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
            Path base, String current, long fullSize, Progress progress, AtomicBoolean cancelFlag,
            Map<String, ManifestAsset> verifiedManifest) {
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
                JsonObject rel = v.equals(version) ? latestRelease : fetchRelease(client, v, latestRelease, cancelFlag);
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
                String finalDigest = finalAsset.get("digest").getAsString();
                long finalSize = finalAsset.get("size").getAsLong();
                enforceManifestAsset(verifiedManifest, name, finalDigest, finalSize);
                verify(curJar, finalDigest, finalSize, version, name.endsWith("-installer.jar"));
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

    private static JsonObject fetchRelease(HttpClient client, String version, JsonObject latestRelease, AtomicBoolean cancelFlag) {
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
            HttpResponse<String> resp = sendWithRetry(client, rb.GET().build(), HttpResponse.BodyHandlers::ofString, cancelFlag);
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
                    sleepCancelable(waitMs, cancelFlag);
                    continue;
                }
                return resp;
            } catch (javax.net.ssl.SSLException fatal) {
                throw fatal;
            } catch (IOException e) {
                last = e;
                if (attempt < 3) {
                    sleepCancelable(350L * attempt * attempt, cancelFlag);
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

    /** Capped in-memory subscriber for small manifest/signature payloads. */
    private static final class CappedByteArraySubscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final long maxBytes;
        private final AtomicBoolean cancelFlag;
        private final String label;
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private final java.util.concurrent.CompletableFuture<byte[]> future = new java.util.concurrent.CompletableFuture<>();
        private final AtomicBoolean terminated = new AtomicBoolean(false);
        private Flow.Subscription subscription;

        CappedByteArraySubscriber(long maxBytes, AtomicBoolean cancelFlag, String label) {
            this.maxBytes = maxBytes;
            this.cancelFlag = cancelFlag;
            this.label = label;
        }

        void failNow(Throwable t) {
            if (terminated.compareAndSet(false, true)) {
                if (subscription != null) subscription.cancel();
                future.completeExceptionally(t);
            }
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return future;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            if (terminated.get()) {
                subscription.cancel();
                return;
            }
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> item) {
            if (terminated.get()) return;
            if (cancelFlag != null && cancelFlag.get()) {
                failNow(new CancellationException("Download cancelled"));
                return;
            }
            for (ByteBuffer buffer : item) {
                int rem = buffer.remaining();
                if ((long) out.size() + rem > maxBytes) {
                    failNow(new IOException(label + " exceeds max size: " + maxBytes));
                    return;
                }
                byte[] chunk = new byte[rem];
                buffer.get(chunk);
                out.write(chunk, 0, rem);
            }
        }

        @Override
        public void onError(Throwable throwable) {
            if (!terminated.compareAndSet(false, true)) return;
            future.completeExceptionally(throwable);
        }

        @Override
        public void onComplete() {
            if (!terminated.compareAndSet(false, true)) return;
            future.complete(out.toByteArray());
        }
    }

    /** Counts received bytes + accurate resumed transfer speed and supports cooperative cancellation + Range append. */
    private static final class CountingBodySubscriber implements HttpResponse.BodySubscriber<Void> {
        private final HttpResponse.BodySubscriber<Void> delegate;
        private final long expected;
        private final long baseBytes;
        private final AtomicBoolean cancelFlag;
        private final AtomicBoolean sizeOverflow;
        private final long startNs;
        private final TransferCallback callback;
        private final AtomicBoolean terminated = new AtomicBoolean(false);
        private long received;
        private long lastReportMs;
        private Flow.Subscription subscription;

        CountingBodySubscriber(Path file, long expected, long baseBytes, boolean append, AtomicBoolean cancelFlag, AtomicBoolean sizeOverflow, long startNs, TransferCallback callback) {
            var opts = append
                    ? new StandardOpenOption[] { StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND }
                    : new StandardOpenOption[] { StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING };
            this.delegate = HttpResponse.BodySubscribers.mapping(HttpResponse.BodySubscribers.ofFile(file, opts), path -> null);
            this.expected = expected;
            this.baseBytes = baseBytes;
            this.received = baseBytes;
            this.cancelFlag = cancelFlag;
            this.sizeOverflow = sizeOverflow;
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
            if (terminated.get()) return;
            if (cancelFlag != null && cancelFlag.get()) {
                if (terminated.compareAndSet(false, true)) {
                    if (subscription != null) subscription.cancel();
                    delegate.onError(new CancellationException("Download cancelled"));
                }
                return;
            }
            for (ByteBuffer buffer : item) received += buffer.remaining();
            if (expected > 0 && received > expected) {
                if (terminated.compareAndSet(false, true)) {
                    if (sizeOverflow != null) sizeOverflow.set(true);
                    if (subscription != null) subscription.cancel();
                    delegate.onError(new IOException("Download exceeded expected size: " + received + " > " + expected));
                }
                return;
            }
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
            if (!terminated.compareAndSet(false, true)) return;
            delegate.onError(throwable);
        }

        @Override
        public void onComplete() {
            if (!terminated.compareAndSet(false, true)) return;
            double elapsedSec = Math.max(0.05, (System.nanoTime() - startNs) / 1e9);
            long delta = Math.max(0L, received - baseBytes);
            long bps = (long) (delta / elapsedSec);
            callback.onProgress(received, expected, bps);
            delegate.onComplete();
        }
    }
}
