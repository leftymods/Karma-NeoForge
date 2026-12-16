/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayDeque;
import java.util.concurrent.CompletableFuture;
import net.minecraft.world.level.ChunkPos;
import net.neoforged.neoforge.server.ChunkGenerationScheduler;
import org.junit.jupiter.api.Test;

class ChunkGenerationSchedulerTest {
    @Test
    void overlappingWritesWaitWithoutBlockingIndependentChunks() {
        var tasks = new ArrayDeque<Runnable>();
        var scheduler = new ChunkGenerationScheduler(tasks::addLast);
        var first = new CompletableFuture<Integer>();
        var blocked = scheduler.submit(new ChunkPos(-1, 0), 1, () -> first);
        var neighbor = scheduler.submit(new ChunkPos(1, 0), 1, () -> CompletableFuture.completedFuture(2));
        var independent = scheduler.submit(new ChunkPos(2, 0), 1, () -> CompletableFuture.completedFuture(3));
        while (!tasks.isEmpty()) {
            tasks.removeFirst().run();
        }
        assertThat(blocked).isNotDone();
        assertThat(neighbor).isNotDone();
        assertThat(independent).isCompletedWithValue(3);

        first.completeExceptionally(new IllegalStateException("generation failed"));
        tasks.removeFirst().run();
        assertThat(blocked).isCompletedExceptionally();
        assertThat(neighbor).isCompletedWithValue(2);
        assertThat(tasks).isEmpty();
    }

    @Test
    void synchronousFailureReleasesAllReservedPositions() {
        var scheduler = new ChunkGenerationScheduler(Runnable::run);
        var failed = scheduler.submit(new ChunkPos(0, 0), 1, () -> {
            throw new IllegalStateException("generation failed");
        });
        assertThat(failed).isCompletedExceptionally();
        var retried = scheduler.submit(new ChunkPos(0, 0), 1, () -> CompletableFuture.completedFuture(1));
        assertThat(retried).isCompletedWithValue(1);
    }
}
