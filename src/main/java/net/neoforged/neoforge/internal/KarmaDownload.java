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
import java.util.HexFormat;
import java.util.zip.ZipFile;

public final class KarmaDownload {
    private KarmaDownload() {}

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
                try (var stream = zip.getInputStream(zip.getEntry("META-INF/MANIFEST.MF"))) {
                    var attributes = new java.util.jar.Manifest(stream).getAttributes("net/neoforged/neoforge/internal/versions/neoforge/");
                    if (attributes == null || !version.equals(attributes.getValue("Implementation-Version"))) throw new IOException("Universal version mismatch");
                }
            }
        }
    }

    public static void fetch(HttpClient client, JsonObject release, String url, Path target, String version, Path base, String current) throws Exception {
        String name = target.getFileName().toString();
        URI uri = URI.create(url);
        if (!"https".equalsIgnoreCase(uri.getScheme())) throw new IOException("HTTPS required");
        for (var element : release.getAsJsonArray("assets")) {
            var asset = element.getAsJsonObject();
            if (!name.equals(asset.get("name").getAsString()) || !url.equals(asset.get("browser_download_url").getAsString())) continue;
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
                            if (!"https".equalsIgnoreCase(source.getScheme()) || delta.get("size").getAsLong() >= size) break;
                            var get = HttpRequest.newBuilder(source).timeout(Duration.ofMinutes(2)).build();
                            if (client.send(get, HttpResponse.BodyHandlers.ofFile(patch)).statusCode() != 200) break;
                            KarmaDelta.apply(base, patch, tmp, size);
                            verify(tmp, digest, size, version, name.endsWith("-installer.jar"));
                            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                            return;
                        } catch (IOException | RuntimeException invalid) {
                            System.err.println("Karma delta unavailable, using full jar: " + invalid);
                        } finally {
                            Files.deleteIfExists(patch);
                        }
                        break;
                    }
                }
                var request = HttpRequest.newBuilder(uri).timeout(Duration.ofMinutes(3)).build();
                var response = client.send(request, HttpResponse.BodyHandlers.ofFile(tmp, java.nio.file.StandardOpenOption.WRITE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING));
                if (response.statusCode() != 200) throw new IOException("HTTP " + response.statusCode());
                verify(tmp, digest, size, version, name.endsWith("-installer.jar"));
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return;
            } finally {
                Files.deleteIfExists(tmp);
            }
        }
        throw new IOException("Unknown release asset");
    }
}
