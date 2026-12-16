/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.resource;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jetbrains.annotations.ApiStatus;

/** Split resource preparation across the reload executor without blocking its workers. */
@ApiStatus.Internal
public final class ParallelReload {
    private static final int BATCH = 32;
    private static final int WORKERS = Math.clamp(Integer.getInteger("karma.reloadThreads",
            Runtime.getRuntime().availableProcessors() - 2), 1, 32);

    private ParallelReload() {}

    public static <T> CompletableFuture<Void> forEach(Collection<T> input, Executor executor, Consumer<T> action) {
        var entries = new ArrayList<>(input);
        return run(entries.size(), executor, i -> action.accept(entries.get(i)));
    }

    public static <T, R> CompletableFuture<List<R>> mapOrdered(List<T> input, Executor executor, Function<T, R> action) {
        var entries = new ArrayList<>(input);
        var output = new ArrayList<R>(Collections.nCopies(entries.size(), null));
        return run(entries.size(), executor, i -> output.set(i, action.apply(entries.get(i)))).thenApply(unused -> {
            output.removeIf(Objects::isNull);
            return Collections.unmodifiableList(output);
        });
    }

    private static CompletableFuture<Void> run(int size, Executor executor, java.util.function.IntConsumer action) {
        int workers = Math.min(WORKERS, Math.ceilDiv(size, BATCH));
        var cursor = new AtomicInteger();
        var tasks = new CompletableFuture<?>[workers];
        for (int worker = 0; worker < workers; worker++) {
            tasks[worker] = CompletableFuture.runAsync(() -> {
                for (int start = cursor.getAndAdd(BATCH); start < size; start = cursor.getAndAdd(BATCH)) {
                    int end = Math.min(start + BATCH, size);
                    for (int i = start; i < end; i++) {
                        action.accept(i);
                    }
                }
            }, executor);
        }
        return CompletableFuture.allOf(tasks);
    }
}
