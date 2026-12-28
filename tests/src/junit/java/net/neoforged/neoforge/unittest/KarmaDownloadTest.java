package net.neoforged.neoforge.unittest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import net.neoforged.neoforge.internal.KarmaDownload;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
}
