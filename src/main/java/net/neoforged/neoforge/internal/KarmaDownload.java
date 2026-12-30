/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */
package net.neoforged.neoforge.internal;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStreamReader;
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
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Flow;
import java.util.function.DoubleConsumer;
import java.util.function.Supplier;
import java.util.zip.ZipFile;

public final class KarmaDownload {
    private static final int MAX_CHAIN_STEPS = 8;
    private static final Map<String, JsonObject> RELEASE_CACHE = new ConcurrentHashMap<>();

    private KarmaDownload() {}

    /** Phase, label and completion 0..1 reported to the update UI. */
    public interface Progress {
        void update(String phase, String label, float fraction);
    }

    public static void validateVersion(String version) {
        if (!version.matches("21\\.1\\.[0-9]{1,9}")) throw new IllegalArgumentException("Unsupported Karma version: " + version);
    }

    public static void verify(Path file, String digest, long size, String version, boolean installer) throws Exception {
        validateVersion(version);
        if (size <= 0 || Files.size(file) != size) throw new IOException("Wrong asset size");
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        try (var input = Files.newInputStream(file)) {
            byte[] buffer = new byte[65536];
            for (int count; (count = input.read(buffer)) != -1;) sha.update(buffer, 0, count);
        }
        if (!digest.equalsIgnoreCase("sha256:" + HexFormat.of().formatHex(sha.digest()))) throw new IOException("Wrong SHA-256");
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
                    if (attributes == null || !version.equals(attributes.getValue("Implementation-Version"))) throw new IOException("Universal version mismatch");
                }
            }
        }
    }

    public static void fetch(HttpClient client, JsonObject release, String url, Path target, String version, Path base, String current, Progress progress) throws Exception {
        String name = target.getFileName().toString();
        URI uri = URI.create(url);
        if (!"https".equalsIgnoreCase(uri.getScheme())) throw new IOException("HTTPS required");
        for (var element : release.getAsJsonArray("assets")) {
            var asset = element.getAsJsonObject();
            if (!name.equals(asset.get("name").getAsString()) || !url.equals(asset.get("browser_download_url").getAsString())) continue;
            if (!hasDigest(asset)) throw new IOException("Missing asset digest");
            String digest = asset.get("digest").getAsString();
            long size = asset.get("size").getAsLong();
            Path tmp = Files.createTempFile(target.getParent(), "karma-", ".part");
            try {
                if (Files.isRegularFile(base)) {
                    String wanted = name + ".from-" + current + ".kdl";
                    for (var item : release.getAsJsonArray("assets")) {
                        var delta = item.getAsJsonObject();
                        if (!wanted.equals(delta.get("name").getAsString())) continue;
                        Path patch = Files.createTempFile(target.getParent(), "karma-", ".kdl");
                        try {
                            URI source = URI.create(delta.get("browser_download_url").getAsString());
                            long deltaSize = delta.get("size").getAsLong();
                            if (!"https".equalsIgnoreCase(source.getScheme()) || deltaSize <= 0 || deltaSize >= size) break;
                            progress.update("delta", "Загрузка изменений " + name, 0f);
                            var get = HttpRequest.newBuilder(source).timeout(Duration.ofMinutes(2)).build();
                            var response = sendWithRetry(client, get, () -> info -> new CountingBodySubscriber(patch, deltaSize, f -> progress.update("delta", "Загрузка изменений " + name, (float) f)));
                            if (response.statusCode() != 200) break;
                            progress.update("apply", "Применение изменений " + name, 0f);
                            KarmaDelta.apply(base, patch, tmp, size, f -> progress.update("apply", "Применение изменений " + name, (float) f));
                            verify(tmp, digest, size, version, name.endsWith("-installer.jar"));
                            moveReplace(tmp, target);
                            return;
                        } catch (IOException | RuntimeException invalid) {
                            System.err.println("Karma delta unavailable, using full jar: " + invalid);
                        } finally {
                            Files.deleteIfExists(patch);
                        }
                        break;
                    }
                    if (tryDeltaChain(client, release, name, target, version, base, current, size, progress)) return;
                }
                progress.update("download", "Загрузка " + name, 0f);
                var request = HttpRequest.newBuilder(uri).timeout(Duration.ofMinutes(3)).build();
                var response = sendWithRetry(client, request, () -> info -> new CountingBodySubscriber(tmp, size, f -> progress.update("download", "Загрузка " + name, (float) f)));
                if (response.statusCode() != 200) throw new IOException("HTTP " + response.statusCode());
                verify(tmp, digest, size, version, name.endsWith("-installer.jar"));
                moveReplace(tmp, target);
                return;
            } finally {
                Files.deleteIfExists(tmp);
            }
        }
        throw new IOException("Unknown release asset");
    }

    private static void moveReplace(Path src, Path dst) throws IOException {
        try {
            Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * When the client is older than the direct delta in the latest release, walk intermediate releases
     * (for example 21.1.303 -> 21.1.304 -> 21.1.305), verifying every intermediate jar against its own release digest.
     */
    private static boolean tryDeltaChain(HttpClient client, JsonObject latestRelease, String name, Path target, String version,
            Path base, String current, long fullSize, Progress progress) {
        try {
            String[] curParts = current.split("\\.");
            String[] tgtParts = version.split("\\.");
            if (curParts.length != 3 || tgtParts.length != 3 || !curParts[0].equals(tgtParts[0]) || !curParts[1].equals(tgtParts[1])) return false;
            int cur = Integer.parseInt(curParts[2]);
            int tgt = Integer.parseInt(tgtParts[2]);
            if (tgt <= cur || tgt - cur > MAX_CHAIN_STEPS || tgt - cur < 2) return false;
            String prefix = curParts[0] + "." + curParts[1] + ".";
            List<JsonObject> stepDeltas = new ArrayList<>();
            List<JsonObject> stepFulls = new ArrayList<>();
            List<String> stepVersions = new ArrayList<>();
            long totalDelta = 0;
            String prev = current;
            for (int n = cur + 1; n <= tgt; n++) {
                String v = prefix + n;
                JsonObject rel = v.equals(version) ? latestRelease : fetchRelease(client, v, latestRelease);
                if (rel == null || !rel.has("assets") || !rel.get("assets").isJsonArray()) return false;
                String fullName = name.replace(version, v);
                JsonObject full = findAsset(rel, fullName);
                JsonObject delta = findAsset(rel, fullName + ".from-" + prev + ".kdl");
                if (full == null || delta == null || !hasDigest(full) || !hasDigest(delta)) return false;
                long deltaSize = delta.get("size").getAsLong();
                if (deltaSize <= 0) return false;
                totalDelta += deltaSize;
                stepFulls.add(full);
                stepDeltas.add(delta);
                stepVersions.add(v);
                prev = v;
            }
            if (totalDelta >= fullSize) return false;

            Path curJar = Files.createTempFile(target.getParent(), "karma-chain-", ".jar");
            try {
                Files.copy(base, curJar, StandardCopyOption.REPLACE_EXISTING);
                long done = 0;
                for (int i = 0; i < stepVersions.size(); i++) {
                    String v = stepVersions.get(i);
                    String prevVer = i == 0 ? current : stepVersions.get(i - 1);
                    JsonObject full = stepFulls.get(i);
                    JsonObject delta = stepDeltas.get(i);
                    long deltaSize = delta.get("size").getAsLong();
                    long stepFullSize = full.get("size").getAsLong();
                    String digest = full.get("digest").getAsString();
                    String label = "Изменения " + prevVer + " → " + v;
                    Path patch = Files.createTempFile(target.getParent(), "karma-", ".kdl");
                    Path nextJar = Files.createTempFile(target.getParent(), "karma-chain-", ".jar");
                    try {
                        URI source = URI.create(delta.get("browser_download_url").getAsString());
                        if (!"https".equalsIgnoreCase(source.getScheme())) return false;
                        long baseDone = done;
                        long total = totalDelta;
                        progress.update("delta", "Загрузка " + label, (float) baseDone / total);
                        var get = HttpRequest.newBuilder(source).timeout(Duration.ofMinutes(2)).build();
                        var response = sendWithRetry(client, get, () -> info -> new CountingBodySubscriber(patch, deltaSize,
                                f -> progress.update("delta", "Загрузка " + label, (float) ((baseDone + f * deltaSize) / total))));
                        if (response.statusCode() != 200) return false;
                        progress.update("apply", label, (float) baseDone / total);
                        KarmaDelta.apply(curJar, patch, nextJar, stepFullSize,
                                f -> progress.update("apply", label, (float) ((baseDone + f * deltaSize) / total)));
                        verify(nextJar, digest, stepFullSize, v, name.endsWith("-installer.jar"));
                        Files.move(nextJar, curJar, StandardCopyOption.REPLACE_EXISTING);
                        done += deltaSize;
                    } finally {
                        Files.deleteIfExists(patch);
                        Files.deleteIfExists(nextJar);
                    }
                }
                JsonObject finalAsset = findAsset(latestRelease, name);
                if (finalAsset == null || !hasDigest(finalAsset)) return false;
                verify(curJar, finalAsset.get("digest").getAsString(), finalAsset.get("size").getAsLong(), version, name.endsWith("-installer.jar"));
                Files.move(curJar, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return true;
            } finally {
                Files.deleteIfExists(curJar);
            }
        } catch (Exception invalid) {
            System.err.println("Karma delta chain unavailable, using full jar: " + invalid);
            return false;
        }
    }

    private static JsonObject fetchRelease(HttpClient client, String version, JsonObject latestRelease) {
        String key = releasesBase(latestRelease) + version;
        JsonObject cached = RELEASE_CACHE.get(key);
        if (cached != null) return cached;
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(key))
                    .timeout(Duration.ofSeconds(8))
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "Karma-NeoForge-UpdateChecker")
                    .GET().build();
            HttpResponse<String> resp = sendWithRetry(client, req, HttpResponse.BodyHandlers::ofString);
            if (resp.statusCode() != 200) return null;
            JsonObject parsed = JsonParser.parseString(resp.body()).getAsJsonObject();
            RELEASE_CACHE.put(key, parsed);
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
        IOException last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                return client.send(request, handler.get());
            } catch (IOException e) {
                last = e;
                if (attempt < 3) {
                    try {
                        Thread.sleep(300L * attempt);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw interrupted;
                    }
                }
            }
        }
        throw last;
    }

    private static String releasesBase(JsonObject release) {
        String url = release.has("url") && release.get("url").isJsonPrimitive() ? release.get("url").getAsString() : "";
        int idx = url.indexOf("/releases/");
        if (idx > 0) return url.substring(0, idx) + "/releases/tags/v";
        return "https://api.github.com/repos/leftymods/Karma-NeoForge/releases/tags/v";
    }

    private static JsonObject findAsset(JsonObject release, String name) {
        if (!release.has("assets") || !release.get("assets").isJsonArray()) return null;
        for (var el : release.getAsJsonArray("assets")) {
            if (!el.isJsonObject()) continue;
            JsonObject a = el.getAsJsonObject();
            if (a.has("name") && a.get("name").isJsonPrimitive() && name.equals(a.get("name").getAsString())) return a;
        }
        return null;
    }

    private static boolean hasDigest(JsonObject asset) {
        return asset.has("digest") && asset.get("digest").isJsonPrimitive() && asset.get("digest").getAsString().startsWith("sha256:");
    }

    /** Counts received bytes for the UI while the delegate writes them to disk. */
    private static final class CountingBodySubscriber implements HttpResponse.BodySubscriber<Void> {
        private final HttpResponse.BodySubscriber<Void> delegate;
        private final long expected;
        private final DoubleConsumer fraction;
        private long received;

        CountingBodySubscriber(Path file, long expected, DoubleConsumer fraction) {
            this.delegate = HttpResponse.BodySubscribers.mapping(
                    HttpResponse.BodySubscribers.ofFile(file, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING),
                    path -> null);
            this.expected = expected;
            this.fraction = fraction;
        }

        @Override
        public CompletionStage<Void> getBody() {
            return delegate.getBody();
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            delegate.onSubscribe(subscription);
        }

        @Override
        public void onNext(List<java.nio.ByteBuffer> item) {
            for (var buffer : item) received += buffer.remaining();
            if (expected > 0) fraction.accept(Math.min(1d, (double) received / expected));
            delegate.onNext(item);
        }

        @Override
        public void onError(Throwable throwable) {
            delegate.onError(throwable);
        }

        @Override
        public void onComplete() {
            delegate.onComplete();
        }
    }
}
