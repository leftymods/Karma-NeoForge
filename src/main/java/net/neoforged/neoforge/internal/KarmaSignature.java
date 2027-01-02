/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */
package net.neoforged.neoforge.internal;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Ed25519 signature verifier for OTA manifests and release artifacts.
 * Reads the pinned X.509/SPKI Base64 public key from:
 *   1) -Dkarma.ota.pubkey=<base64>
 *   2) classpath resource /META-INF/karma-ota-pubkey.b64
 */
public final class KarmaSignature {
    private static final Logger LOGGER = LoggerFactory.getLogger("KarmaOTA");
    private static final String KEY_RESOURCE = "/META-INF/karma-ota-pubkey.b64";

    private KarmaSignature() {}

    public static PublicKey loadPinnedPublicKey() {
        boolean explicitProp = false;
        boolean resourcePresent = false;
        String raw = System.getProperty("karma.ota.pubkey");
        if (raw != null && !raw.isBlank()) {
            explicitProp = true;
        } else {
            try (InputStream in = KarmaSignature.class.getResourceAsStream(KEY_RESOURCE)) {
                if (in != null) {
                    resourcePresent = true;
                    raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
            } catch (IOException e) {
                throw new IllegalStateException("Failed to read pinned Karma OTA Ed25519 public key resource: " + e.getMessage(), e);
            }
        }
        if (raw == null) return null;
        if (!raw.isEmpty() && raw.charAt(0) == '\uFEFF') {
            raw = raw.substring(1);
        }
        String clean = raw.replaceAll("\\s+", "");
        if (clean.isEmpty()) {
            if (explicitProp || resourcePresent || isSignatureRequired()) {
                throw new IllegalStateException("Pinned Karma OTA Ed25519 public key is empty after trimming");
            }
            return null;
        }
        try {
            Base64.Decoder decoder = (clean.indexOf('-') >= 0 || clean.indexOf('_') >= 0)
                    ? Base64.getUrlDecoder()
                    : Base64.getDecoder();
            byte[] spki = decoder.decode(clean);
            return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(spki));
        } catch (Exception e) {
            LOGGER.warn("Invalid pinned Karma OTA Ed25519 public key: {}", e.toString());
            throw new IllegalStateException("Invalid pinned Karma OTA Ed25519 public key: " + e.getMessage(), e);
        }
    }

    public static boolean isSignatureRequired() {
        return Boolean.parseBoolean(System.getProperty("karma.ota.requireSignature", "false"));
    }

    public static boolean verifyFile(Path file, byte[] signatureBytes, PublicKey key) throws IOException {
        if (key == null || signatureBytes == null || signatureBytes.length != 64) {
            return false;
        }
        try {
            Signature sig = Signature.getInstance("Ed25519");
            sig.initVerify(key);
            byte[] buf = new byte[65536];
            try (InputStream in = Files.newInputStream(file)) {
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (n > 0) sig.update(buf, 0, n);
                }
            }
            return sig.verify(signatureBytes);
        } catch (Exception e) {
            LOGGER.warn("Ed25519 verification error for {}: {}", file.getFileName(), e.toString());
            return false;
        }
    }
}
