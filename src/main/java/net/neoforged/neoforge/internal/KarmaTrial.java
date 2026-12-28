package net.neoforged.neoforge.internal;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

/** Only restore known launch metadata, never game data or paths supplied by a release. */
public final class KarmaTrial {
    private KarmaTrial() {}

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
        try {
            if (!Files.exists(pending) || !Files.readString(pending).equals(version)) return;
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    if (!Files.exists(pending) || !Files.readString(pending).equals(version)) return;
                    for (Path target : targets) {
                        Path backup = trial.resolve(target.getFileName());
                        if (!Files.isRegularFile(backup)) continue;
                        Path tmp = Files.createTempFile(target.getParent(), "restore-", ".tmp");
                        Files.copy(backup, tmp, StandardCopyOption.REPLACE_EXISTING);
                        Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    }
                    Files.move(pending, trial.resolve("failed"), StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException e) {
                    System.err.println("Karma rollback failed: " + e);
                }
            }, "Karma startup rollback"));
        } catch (IOException e) {
            System.err.println("Karma trial unavailable: " + e);
        }
    }

    public static void confirm(Path root, String version) {
        Path pending = root.resolve("karma-updates/trial/pending");
        try {
            if (Files.exists(pending) && Files.readString(pending).equals(version)) Files.delete(pending);
        } catch (IOException e) {
            System.err.println("Karma startup confirmation failed: " + e);
        }
    }
}
