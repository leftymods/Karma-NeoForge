package net.neoforged.neoforge.internal;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.HexFormat;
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

    private static String backupBase(Path target) {
        String norm = target.toAbsolutePath().normalize().toString().replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            String hash = HexFormat.of().formatHex(sha.digest(norm.getBytes(StandardCharsets.UTF_8))).substring(0, 16);
            return target.getFileName().toString() + "." + hash;
        } catch (Exception e) {
            return target.getFileName().toString();
        }
    }

    private static String backupKey(Path target) {
        return backupBase(target) + ".bak";
    }

    private static String absentKey(Path target) {
        return backupBase(target) + ".absent";
    }

    public static void snapshot(Path root, String next, List<Path> targets) throws IOException {
        Path trial = root.resolve("karma-updates/trial");
        Files.createDirectories(trial);
        clearStalePendingIfFailed(root, null);
        Path pending = trial.resolve("pending");
        if (Files.exists(pending)) {
            throw new IOException("Trial already pending: " + Files.readString(pending, StandardCharsets.UTF_8).trim());
        }
        cleanupMarkers(trial);
        for (Path target : targets) {
            Path backup = trial.resolve(backupKey(target));
            Path absent = trial.resolve(absentKey(target));
            if (Files.isRegularFile(target)) {
                Files.copy(target, backup, StandardCopyOption.REPLACE_EXISTING);
                Files.deleteIfExists(absent);
            } else {
                Files.deleteIfExists(backup);
                Files.writeString(absent, target.toAbsolutePath().normalize().toString(), StandardCharsets.UTF_8);
            }
        }
        Files.writeString(pending, next, StandardCharsets.UTF_8);
    }

    public static void watch(Path root, String version, List<Path> targets) {
        Path trial = root.resolve("karma-updates/trial");
        Path pending = trial.resolve("pending");
        Path running = trial.resolve("running");
        ready = false;
        crashed = false;
        try {
            if (!Files.exists(pending)) return;
            String pendingVer = Files.readString(pending, StandardCharsets.UTF_8).trim();
            if (!pendingVer.equals(version)) {
                clearStalePendingIfFailed(root, version);
                return;
            }
            if (Files.exists(running)) {
                restore(trial, pending, running, targets);
                return;
            }
            Files.writeString(running, version, StandardCharsets.UTF_8);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    if (!Files.exists(pending) || !Files.readString(pending, StandardCharsets.UTF_8).trim().equals(version)) return;
                    restore(trial, pending, running, targets);
                } catch (IOException e) {
                    System.err.println("Karma rollback failed: " + e);
                }
            }, "Karma startup rollback"));
        } catch (IOException e) {
            System.err.println("Karma trial unavailable: " + e);
        }
    }

    /**
     * Recovers from a stuck trial/pending marker when the update never launched (running absent)
     * and the apply log ends with ERROR. Returns true if a stale pending trial was cleared.
     */
    public static boolean clearStalePendingIfFailed(Path root, String currentVersion) {
        Path trial = root.resolve("karma-updates/trial");
        Path pending = trial.resolve("pending");
        Path running = trial.resolve("running");
        try {
            if (!Files.isRegularFile(pending) || Files.exists(running)) return false;
            String pendingVer = Files.readString(pending, StandardCharsets.UTF_8).trim();
            if (currentVersion != null && !currentVersion.isEmpty() && pendingVer.equals(currentVersion)) {
                return false;
            }
            Path updates = root.resolve("karma-updates");
            Path failedLog = findFailedLog(updates);
            if (failedLog == null) return false;
            System.err.println("Karma OTA warning: clearing stale pending trial " + pendingVer
                    + " (current=" + (currentVersion == null ? "unknown" : currentVersion)
                    + ") because " + failedLog.getFileName() + " ended with ERROR");
            try {
                Files.writeString(failedLog, "\nCLEARED stale pending " + pendingVer + "\n",
                        StandardCharsets.UTF_8, StandardOpenOption.APPEND);
            } catch (IOException ignored) {}
            Files.deleteIfExists(pending);
            cleanupMarkers(trial);
            return true;
        } catch (IOException e) {
            System.err.println("Karma stale pending check failed: " + e);
            return false;
        }
    }

    private static Path findFailedLog(Path updates) {
        for (String name : new String[] { "apply.log", "apply-libs.log" }) {
            Path log = updates.resolve(name);
            if (!Files.isRegularFile(log)) continue;
            try {
                List<String> lines = Files.readAllLines(log, StandardCharsets.UTF_8);
                for (int i = lines.size() - 1; i >= 0; i--) {
                    String line = lines.get(i);
                    if (!line.isEmpty() && line.charAt(0) == '\uFEFF') line = line.substring(1);
                    line = line.trim();
                    if (line.isEmpty()) continue;
                    if (line.startsWith("ERROR")) return log;
                    break;
                }
            } catch (IOException ignored) {}
        }
        return null;
    }

    /** Restores backups explicitly (e.g. when a server installer fails mid-update). */
    public static void rollback(Path root, String version, List<Path> targets) {
        Path trial = root.resolve("karma-updates/trial");
        Path pending = trial.resolve("pending");
        Path running = trial.resolve("running");
        try {
            if (!Files.exists(pending) || !Files.readString(pending, StandardCharsets.UTF_8).trim().equals(version)) return;
            restore(trial, pending, running, targets);
        } catch (IOException e) {
            System.err.println("Karma explicit rollback failed: " + e);
        }
    }

    private static void restore(Path trial, Path pending, Path running, List<Path> targets) throws IOException {
        for (Path target : targets) {
            Path backup = trial.resolve(backupKey(target));
            Path absent = trial.resolve(absentKey(target));
            if (Files.isRegularFile(backup)) {
                Path parent = target.toAbsolutePath().getParent();
                if (parent != null) Files.createDirectories(parent);
                Path tmp = Files.createTempFile(parent, "restore-", ".tmp");
                try {
                    Files.copy(backup, tmp, StandardCopyOption.REPLACE_EXISTING);
                    moveReplace(tmp, target);
                } finally {
                    Files.deleteIfExists(tmp);
                    Files.deleteIfExists(backup);
                }
                Files.deleteIfExists(absent);
            } else if (Files.isRegularFile(absent)) {
                Files.deleteIfExists(target);
                Files.deleteIfExists(absent);
            }
        }
        cleanupMarkers(trial);
        Files.move(pending, trial.resolve("failed"), StandardCopyOption.REPLACE_EXISTING);
        Files.deleteIfExists(running);
    }

    private static void moveReplace(Path src, Path dst) throws IOException {
        try {
            Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void cleanupMarkers(Path trial) {
        if (!Files.isDirectory(trial)) return;
        for (String glob : new String[] { "*.bak", "*.absent" }) {
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(trial, glob)) {
                for (Path p : ds) Files.deleteIfExists(p);
            } catch (IOException ignored) {}
        }
    }

    public static void confirm(Path root, String version) {
        Path trial = root.resolve("karma-updates/trial");
        Path pending = trial.resolve("pending");
        try {
            if (Files.exists(pending) && Files.readString(pending, StandardCharsets.UTF_8).trim().equals(version)) {
                Files.delete(pending);
                Files.deleteIfExists(trial.resolve("running"));
                cleanupMarkers(trial);
                cleanOldUpdateArtifacts(root, version);
            }
        } catch (IOException e) {
            System.err.println("Karma startup confirmation failed: " + e);
        }
    }

    private static void cleanOldUpdateArtifacts(Path root, String version) {
        Path updates = root.resolve("karma-updates");
        if (Files.isDirectory(updates)) {
            deleteRecursively(updates.resolve("staged-libs"));
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(updates)) {
                for (Path entry : ds) {
                    if (!Files.isRegularFile(entry) || Files.isSymbolicLink(entry)) continue;
                    String name = entry.getFileName().toString();
                    boolean isStaleScript = name.startsWith("install-karma-") && (name.endsWith(".ps1") || name.endsWith(".log"));
                    boolean isStaleInstallLog = name.startsWith("install-")
                            && (name.endsWith(".log") || name.endsWith(".log.out") || name.endsWith(".log.err"))
                            && (version == null || version.isEmpty() || !name.startsWith("install-" + version + ".log"));
                    if (isStaleScript || isStaleInstallLog) {
                        try {
                            Files.deleteIfExists(entry);
                        } catch (IOException ignored) {}
                    }
                }
            } catch (IOException ignored) {}
        }
        cleanBackupDirs(root);
        Path parent = root.toAbsolutePath().normalize().getParent();
        if (parent != null && (Files.isRegularFile(parent.resolve("mmc-pack.json")) || Files.isRegularFile(parent.resolve("instance.cfg")))) {
            cleanBackupDirs(parent);
        }
    }

    private static void cleanBackupDirs(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) return;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "karma-backup-*")) {
            for (Path entry : ds) {
                if (Files.isDirectory(entry) && !Files.isSymbolicLink(entry)) {
                    deleteRecursively(entry);
                }
            }
        } catch (IOException ignored) {}
    }

    private static void deleteRecursively(Path target) {
        if (target == null || !Files.exists(target)) return;
        try {
            if (Files.isDirectory(target) && !Files.isSymbolicLink(target)) {
                try (DirectoryStream<Path> ds = Files.newDirectoryStream(target)) {
                    for (Path child : ds) {
                        deleteRecursively(child);
                    }
                }
            }
            Files.deleteIfExists(target);
        } catch (IOException ignored) {}
    }

    /** Confirm a trial only after a healthy startup and a clean shutdown. */
    public static void confirmOnShutdown(Path root, String version) {
        if (!ready || crashed) return;
        confirm(root, version);
    }
}
