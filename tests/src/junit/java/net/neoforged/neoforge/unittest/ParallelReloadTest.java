/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import net.neoforged.neoforge.resource.ParallelReload;
import org.junit.jupiter.api.Test;

class ParallelReloadTest {
    @Test
    void usesSuppliedExecutorAndKeepsOrder() {
        var tasks = new ArrayDeque<Runnable>();
        var input = IntStream.range(0, 1001).boxed().toList();
        var result = ParallelReload.mapOrdered(input, tasks::addLast, i -> i % 3 == 0 ? null : i);
        assertThat(result).isNotDone();
        while (!tasks.isEmpty()) tasks.removeLast().run();
        assertThat(result.join()).containsExactlyElementsOf(input.stream().filter(i -> i % 3 != 0).toList());
    }

    @Test
    void unevenBatchesCompleteOnce() {
        var input = IntStream.range(0, 10003).boxed().toList();
        try (var executor = Executors.newFixedThreadPool(4)) {
            var output = ParallelReload.mapOrdered(input, executor, i -> i).join();
            assertThat(output).containsExactlyElementsOf(input);
        }
    }

    @Test
    void failureReachesReloadBarrier() {
        var result = ParallelReload.forEach(List.of(1), Runnable::run, ignored -> {
            throw new IllegalArgumentException("bad resource");
        });
        assertThat(result).isCompletedExceptionally();
    }
}
