package net.neoforged.neoforge.client;

import java.nio.file.Path;

/**
 * Retained as a compatibility no-op: Karma follows a pure-code optimization policy
 * and no longer modifies user or mod configuration files.
 */
public final class KarmaFpsDefaults {
    private KarmaFpsDefaults() {}

    public static void applyOnce(Path gameDir) {
        // Intentionally no-op.
    }
}
