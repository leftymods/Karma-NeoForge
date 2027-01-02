package net.neoforged.neodev.installer;

import net.neoforged.neodev.utils.MavenIdentifier;
import org.gradle.api.logging.Logger;
import org.gradle.api.logging.Logging;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.function.Function;

/**
 * For each file in a collection, finds the repository that the file came from.
 */
class LibraryCollector {
    public static List<Library> resolveLibraries(List<URI> repositoryUrls, Collection<IdentifiedFile> libraries, String neoForgeVersion) throws IOException {
        var collector = new LibraryCollector(repositoryUrls, neoForgeVersion);
        for (var library : libraries) {
            collector.addLibrary(library.getFile().getAsFile().get(), library.getIdentifier().get());
        }

        var result = collector.libraries.stream().map(future -> {
            try {
                return future.get();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }).toList();
        LOGGER.info("Collected {} libraries", result.size());
        return result;
    }

    private static final Logger LOGGER = Logging.getLogger(LibraryCollector.class);
    /**
     * Hosts from which we allow the installer to download.
     * We whitelist here to avoid redirecting player download traffic to anyone not affiliated with Mojang or us.
     */
    private static final List<String> HOST_WHITELIST = List.of(
            "minecraft.net",
            "neoforged.net",
            "mojang.com"
    );

    private static final URI MOJANG_MAVEN = URI.create("https://libraries.minecraft.net");
    private static final URI NEOFORGED_MAVEN = URI.create("https://maven.neoforged.net/releases");

    private final List<URI> repositoryUrls;
    private final String neoForgeVersion;

    private final List<Future<Library>> libraries = new ArrayList<>();

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private LibraryCollector(List<URI> repoUrl, String neoForgeVersion) {
        this.repositoryUrls = new ArrayList<>(repoUrl);
        this.neoForgeVersion = neoForgeVersion;

        // Only remote repositories make sense (no maven local)
        repositoryUrls.removeIf(it -> {
            String scheme = it.getScheme();
            if (scheme == null) return true;
            var lowercaseScheme = scheme.toLowerCase(Locale.ROOT);
            return !lowercaseScheme.equals("https") && !lowercaseScheme.equals("http");
        });
        // Allow only URLs from whitelisted hosts
        repositoryUrls.removeIf(uri -> {
            String host = uri.getHost();
            if (host == null) return true;
            var lowercaseHost = host.toLowerCase(Locale.ROOT);
            return HOST_WHITELIST.stream().noneMatch(it -> lowercaseHost.equals(it) || lowercaseHost.endsWith("." + it));
        });
        // Always try Mojang Maven first, then our installer Maven
        repositoryUrls.removeIf(it -> MOJANG_MAVEN.getHost().equals(it.getHost()));
        repositoryUrls.removeIf(it -> NEOFORGED_MAVEN.getHost().equals(it.getHost())
                && it.getPath() != null && it.getPath().startsWith(NEOFORGED_MAVEN.getPath()));
        repositoryUrls.add(0, NEOFORGED_MAVEN);
        repositoryUrls.add(0, MOJANG_MAVEN);

        LOGGER.info("Collecting libraries from:");
        for (var repo : repositoryUrls) {
            LOGGER.info(" - {}", repo);
        }
    }

    private void addLibrary(File file, MavenIdentifier identifier) throws IOException {
        final String name = identifier.artifactNotation();
        final String path = identifier.repositoryPath();

        var sha1 = sha1Hash(file.toPath());
        var fileSize = Files.size(file.toPath());

        // Local Karma-bundled earlydisplay & modlauncher artifacts (pinned to immutable versioned release tag)
        if ("net.neoforged.fancymodloader:earlydisplay:4.0.45-karma".equals(name)) {
            String url = bundledReleaseUrl("earlydisplay-4.0.45-karma.jar");
            LOGGER.info("  Bundled local artifact {} -> {}", name, url);
            libraries.add(CompletableFuture.completedFuture(new Library(
                    name,
                    new LibraryDownload(new LibraryArtifact(sha1, fileSize, url, path))
            )));
            return;
        }
        if ("cpw.mods:modlauncher:11.0.5-karma".equals(name)) {
            String url = bundledReleaseUrl("modlauncher-11.0.5-karma.jar");
            LOGGER.info("  Bundled local artifact {} -> {}", name, url);
            libraries.add(CompletableFuture.completedFuture(new Library(
                    name,
                    new LibraryDownload(new LibraryArtifact(sha1, fileSize, url, path))
            )));
            return;
        }

        // Try each configured repository in-order to find the file
        CompletableFuture<Library> libraryFuture = null;
        for (var repositoryUrl : repositoryUrls) {
            var artifactUri = joinUris(repositoryUrl, path);
            var request = HttpRequest.newBuilder(artifactUri)
                    .timeout(Duration.ofSeconds(30))
                    .method("HEAD", HttpRequest.BodyPublishers.noBody())
                    .build();

            Function<String, CompletableFuture<Library>> makeRequest = (String previousError) -> {
                return sendWithRetry(request, artifactUri, 3)
                        .thenApply(response -> {
                            if (response.statusCode() != 200) {
                                LOGGER.info("  Got {} for {}", response.statusCode(), artifactUri);
                                String message = "Could not find %s: %d".formatted(artifactUri, response.statusCode());
                                // Prepend error message from previous repo if they all fail
                                if (previousError != null) {
                                    message = previousError + "\n" + message;
                                }
                                throw new RuntimeException(message);
                            }
                            LOGGER.info("  Found {} -> {}", name, artifactUri);
                            return new Library(
                                    name,
                                    new LibraryDownload(new LibraryArtifact(
                                            sha1,
                                            fileSize,
                                            artifactUri.toString(),
                                            path)));
                        });
            };

            if (libraryFuture == null) {
                libraryFuture = makeRequest.apply(null);
            } else {
                libraryFuture = libraryFuture.exceptionallyCompose(error -> {
                    if (error instanceof CompletionException e) {
                        return makeRequest.apply(e.getCause().getMessage());
                    }
                    return makeRequest.apply(error.getMessage());
                });
            }
        }

        libraries.add(libraryFuture);
    }

    /** The repository drops a few TLS handshakes or returns transient 429/5xx when many libraries are probed at once. */
    private CompletableFuture<HttpResponse<Void>> sendWithRetry(HttpRequest request, URI uri, int attempts) {
        return httpClient.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                .thenCompose(response -> {
                    int code = response.statusCode();
                    if (attempts > 1 && (code == 429 || code == 502 || code == 503 || code == 504)) {
                        long waitMs = parseRetryAfterMs(response, attempts);
                        LOGGER.info("  Retrying {} after HTTP {} in {} ms", uri, code, waitMs);
                        return CompletableFuture.supplyAsync(() -> null, CompletableFuture.delayedExecutor(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS))
                                .thenCompose(ignored -> sendWithRetry(request, uri, attempts - 1));
                    }
                    return CompletableFuture.completedFuture(response);
                })
                .exceptionallyCompose(error -> {
                    if (attempts <= 1) return CompletableFuture.failedFuture(error);
                    LOGGER.info("  Retrying {} after {}", uri, error.getMessage());
                    return CompletableFuture.supplyAsync(() -> null, CompletableFuture.delayedExecutor(300, java.util.concurrent.TimeUnit.MILLISECONDS))
                            .thenCompose(ignored -> sendWithRetry(request, uri, attempts - 1));
                });
    }

    private static long parseRetryAfterMs(HttpResponse<?> response, int attempts) {
        String ra = response.headers().firstValue("retry-after").orElse("");
        if (!ra.isBlank()) {
            try {
                long secs = Long.parseLong(ra.trim());
                return Math.max(500L, Math.min(10_000L, secs * 1000L));
            } catch (NumberFormatException ignored) {}
        }
        int retryNum = Math.max(1, 4 - attempts);
        return 600L * retryNum * retryNum;
    }

    private String bundledReleaseUrl(String assetName) {
        if (neoForgeVersion == null || neoForgeVersion.isBlank()) {
            throw new IllegalStateException("neoForgeVersion required for bundled artifact URL: " + assetName);
        }
        String tag = neoForgeVersion.startsWith("v") || neoForgeVersion.startsWith("V") ? neoForgeVersion : "v" + neoForgeVersion;
        return "https://github.com/leftymods/Karma-NeoForge/releases/download/" + tag + "/" + assetName;
    }

    static String sha1Hash(Path path) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }

        try (var in = Files.newInputStream(path);
                var din = new DigestInputStream(in, digest)) {
            byte[] buffer = new byte[8192];
            while (din.read(buffer) != -1) {
            }
        }

        return HexFormat.of().formatHex(digest.digest());
    }

    private static URI joinUris(URI repositoryUrl, String path) {
        var baseUrl = repositoryUrl.toString();
        if (baseUrl.endsWith("/") && path.startsWith("/")) {
            while (path.startsWith("/")) {
                path = path.substring(1);
            }
            return URI.create(baseUrl + path);
        } else if (!baseUrl.endsWith("/") && !path.startsWith("/")) {
            return URI.create(baseUrl + "/" + path);
        } else {
            return URI.create(baseUrl + path);
        }
    }
}
