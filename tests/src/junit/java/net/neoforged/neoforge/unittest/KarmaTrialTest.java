package net.neoforged.neoforge.unittest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import net.neoforged.neoforge.internal.KarmaTrial;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KarmaTrialTest {
    @Test
    void cleanShutdownConfirmsTrial(@TempDir Path root) throws Exception {
        Path target = root.resolve("patch.json");
        Files.writeString(target, "old");
        List<Path> targets = List.of(target);
        KarmaTrial.watch(root, "21.1.305", targets);
        KarmaTrial.snapshot(root, "21.1.305", targets);
        Files.writeString(target, "new");
        Path trial = root.resolve("karma-updates/trial");
        Files.writeString(trial.resolve("running"), "21.1.305");
        KarmaTrial.markReady();
        KarmaTrial.confirmOnShutdown(root, "21.1.305");
        assertFalse(Files.exists(trial.resolve("pending")));
        assertFalse(Files.exists(trial.resolve("running")));
        assertFalse(Files.exists(trial.resolve("failed")));
        assertEquals("new", Files.readString(target));
    }

    @Test
    void crashedTrialRollsBackOnNextLaunch(@TempDir Path root) throws Exception {
        Path target = root.resolve("patch.json");
        Files.writeString(target, "old");
        List<Path> targets = List.of(target);
        KarmaTrial.watch(root, "21.1.305", targets);
        KarmaTrial.snapshot(root, "21.1.305", targets);
        Files.writeString(target, "new");
        Path trial = root.resolve("karma-updates/trial");
        Files.writeString(trial.resolve("running"), "21.1.305");
        KarmaTrial.markReady();
        KarmaTrial.markCrashed();
        KarmaTrial.confirmOnShutdown(root, "21.1.305");
        assertTrue(Files.exists(trial.resolve("pending")));
        assertEquals("new", Files.readString(target));

        KarmaTrial.watch(root, "21.1.305", targets);
        assertEquals("old", Files.readString(target));
        assertFalse(Files.exists(trial.resolve("pending")));
        assertFalse(Files.exists(trial.resolve("running")));
        assertTrue(Files.exists(trial.resolve("failed")));
    }

    @Test
    void hardCrashWithoutShutdownRollsBackOnNextLaunch(@TempDir Path root) throws Exception {
        Path target = root.resolve("patch.json");
        Files.writeString(target, "old");
        List<Path> targets = List.of(target);
        KarmaTrial.watch(root, "21.1.305", targets);
        KarmaTrial.snapshot(root, "21.1.305", targets);
        Files.writeString(target, "new");
        Path trial = root.resolve("karma-updates/trial");
        Files.writeString(trial.resolve("running"), "21.1.305");

        KarmaTrial.watch(root, "21.1.305", targets);
        assertEquals("old", Files.readString(target));
        assertFalse(Files.exists(trial.resolve("pending")));
        assertFalse(Files.exists(trial.resolve("running")));
        assertTrue(Files.exists(trial.resolve("failed")));
    }

    @Test
    void unreadyLaunchDoesNotConfirm(@TempDir Path root) throws Exception {
        Path target = root.resolve("patch.json");
        Files.writeString(target, "old");
        List<Path> targets = List.of(target);
        KarmaTrial.watch(root, "21.1.305", targets);
        KarmaTrial.snapshot(root, "21.1.305", targets);
        Path trial = root.resolve("karma-updates/trial");
        Files.writeString(trial.resolve("running"), "21.1.305");
        KarmaTrial.confirmOnShutdown(root, "21.1.305");
        assertTrue(Files.exists(trial.resolve("pending")));
    }

    @Test
    void watchIgnoresOtherVersion(@TempDir Path root) throws Exception {
        Path target = root.resolve("patch.json");
        Files.writeString(target, "old");
        List<Path> targets = List.of(target);
        KarmaTrial.watch(root, "21.1.305", targets);
        KarmaTrial.snapshot(root, "21.1.305", targets);
        Files.writeString(target, "new");
        Path trial = root.resolve("karma-updates/trial");
        KarmaTrial.watch(root, "21.1.304", targets);
        assertTrue(Files.exists(trial.resolve("pending")));
        assertFalse(Files.exists(trial.resolve("running")));
        assertEquals("new", Files.readString(target));
    }
}
