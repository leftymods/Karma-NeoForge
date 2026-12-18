/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.logging.LogUtils;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import net.neoforged.fml.loading.FMLLoader;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

/** Lightweight OTA update check (notification only, no auto-install). */
public final class KarmaUpdateChecker {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final String DEFAULT_URL = "https://api.github.com/repos/leftymods/Karma-NeoForge/releases/latest";
    private static final AtomicReference<Result> RESULT = new AtomicReference<>(Result.NONE);
    private static volatile boolean started;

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

    private static void check(String url) {
        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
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
                RESULT.set(new Result(true, tag, html != null ? html : "https://github.com/leftymods/Karma-NeoForge/releases"));
                LOGGER.info("Karma update available: {} (current {})", tag, currentVersion());
            }
        } catch (Exception e) {
            LOGGER.debug("Karma update check skipped: {}", e.toString());
        }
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
    private static String getString(JsonObject json, String key) {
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

    public record Result(boolean available, @Nullable String latest, @Nullable String url) {
        static final Result NONE = new Result(false, null, null);
    }
}
