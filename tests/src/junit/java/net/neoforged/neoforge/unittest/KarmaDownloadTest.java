package net.neoforged.neoforge.unittest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import net.neoforged.neoforge.internal.KarmaDownload;
import net.neoforged.neoforge.internal.KarmaDelta;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KarmaDownloadTest {
    @Test
    void verifyRelease(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("installer.jar");
        try (var zip = new ZipOutputStream(Files.newOutputStream(file))) {
            zip.putNextEntry(new ZipEntry("install_profile.json"));
            zip.putNextEntry(new ZipEntry("version.json"));
            zip.write("{\"id\":\"neoforge-21.1.303\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        long size = Files.size(file);
        String digest = "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        KarmaDownload.verify(file, digest, size, "21.1.303", true);
        assertThrows(IOException.class, () -> KarmaDownload.verify(file, digest, size, "21.1.302", true));
        assertThrows(IOException.class, () -> KarmaDownload.verify(file, "bad", size, "21.1.303", true));
        assertThrows(IOException.class, () -> KarmaDownload.verify(file, digest, size + 1, "21.1.303", true));
        assertThrows(IOException.class, () -> KarmaDownload.verify(file, digest, size, "21.1.303", false));
        assertThrows(IllegalArgumentException.class, () -> KarmaDownload.validateVersion("21.1.303/.."));
        assertThrows(IllegalArgumentException.class, () -> KarmaDownload.validateVersion("21.2.303"));
    }

    @Test
    void deltaApplyReportsProgress(@TempDir Path dir) throws Exception {
        Path base = dir.resolve("base.jar");
        Files.writeString(base, "a".repeat(70000));
        Path target = dir.resolve("target.jar");
        String literal = "b".repeat(1000);
        Files.writeString(target, "a".repeat(65536) + literal);
        Path patch = dir.resolve("patch.kdl");
        try (var out = new java.io.DataOutputStream(Files.newOutputStream(patch))) {
            out.writeInt(0x4b444c31);
            out.writeInt(65536);
            out.writeInt(0);
            out.writeInt(-1000);
            out.write(literal.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        var seen = new java.util.concurrent.CopyOnWriteArrayList<Float>();
        Path result = dir.resolve("result.jar");
        KarmaDelta.apply(base, patch, result, 65536 + 1000L, f -> seen.add((float) (double) f));
        assertTrue(Files.mismatch(target, result) == -1, "delta must rebuild the target exactly");
        assertTrue(seen.stream().anyMatch(f -> f > 0.9f), "progress must approach 1, got " + seen);
    }
}
