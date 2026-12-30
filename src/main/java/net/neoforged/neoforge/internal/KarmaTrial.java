package net.neoforged.neoforge.internal;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

/** Only restore known launch metadata, never game data or paths supplied by a release. */
public final class KarmaTrial {
    private static volatile boolean ready;
    private static volatile boolean crashed;

    private KarmaTrial() {}

    /** Marks the current launch as healthy so a clean shutdown may confirm the update. */
    public static void markReady() {
        ready = true;
    }

    /** Marks that the game showed a crash screen; the next exit rolls back the trial update. */
    public static void markCrashed() {
        crashed = true;
    }

    public static void snapshot(Path root, String next, List<Path> targets) throws IOException {
        Path trial = root.resolve("karma-updates/trial");
        Files.createDirectories(trial);
        if (Files.exists(trial.resolve("pending"))) throw new IOException("Trial already pending");
        for (Path target : targets) {
            Path backup = trial.resolve(target.getFileName());
            if (Files.isRegularFile(target)) Files.copy(target, backup, StandardCopyOption.REPLACE_EXISTING);
            else Files.deleteIfExists(backup);
        }
        Files.writeString(trial.resolve("pending"), next);
    }

    public static void watch(Path root, String version, List<Path> targets) {
        Path trial = root.resolve("karma-updates/trial");
        Path pending = trial.resolve("pending");
        Path running = trial.resolve("running");
        ready = false;
        crashed = false;
        try {
            if (!Files.exists(pending) || !Files.readString(pending).equals(version)) return;
            if (Files.exists(running)) {
                restore(trial, pending, running, targets);
                return;
            }
            Files.writeString(running, version);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    if (!Files.exists(pending) || !Files.readString(pending).equals(version)) return;
                    restore(trial, pending, running, targets);
                } catch (IOException e) {
                    System.err.println("Karma rollback failed: " + e);
                }
            }, "Karma startup rollback"));
        } catch (IOException e) {
            System.err.println("Karma trial unavailable: " + e);
        }
    }

    private static void restore(Path trial, Path pending, Path running, List<Path> targets) throws IOException {
        for (Path target : targets) {
            Path backup = trial.resolve(target.getFileName());
            if (!Files.isRegularFile(backup)) continue;
            Path tmp = Files.createTempFile(target.getParent(), "restore-", ".tmp");
            try {
                Files.copy(backup, tmp, StandardCopyOption.REPLACE_EXISTING);
                try {
                    Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
        }
        Files.move(pending, trial.resolve("failed"), StandardCopyOption.REPLACE_EXISTING);
        Files.deleteIfExists(running);
    }

    public static void confirm(Path root, String version) {
        Path trial = root.resolve("karma-updates/trial");
        Path pending = trial.resolve("pending");
        try {
            if (Files.exists(pending) && Files.readString(pending).equals(version)) {
                Files.delete(pending);
                Files.deleteIfExists(trial.resolve("running"));
            }
        } catch (IOException e) {
            System.err.println("Karma startup confirmation failed: " + e);
        }
    }

    /** Confirm a trial only after a healthy startup and a clean shutdown. */
    public static void confirmOnShutdown(Path root, String version) {
        if (!ready || crashed) return;
        confirm(root, version);
    }
}
