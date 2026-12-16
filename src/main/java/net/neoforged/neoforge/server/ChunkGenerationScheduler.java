/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.server;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;
import net.minecraft.world.level.ChunkPos;
import org.jetbrains.annotations.ApiStatus;

/**
 * Coordinates overlapping world generation writes within one level. Workers encountering a busy
 * chunk resume after its writer finishes, leaving the pool free for independent regions.
 */
@ApiStatus.Internal
public final class ChunkGenerationScheduler {
    private final Long2ObjectOpenHashMap<CompletableFuture<Void>> writers = new Long2ObjectOpenHashMap<>();
    private final Executor executor;

    public ChunkGenerationScheduler(Executor executor) {
        this.executor = executor;
    }

    public <T> CompletableFuture<T> submit(ChunkPos center, int radius, Supplier<CompletableFuture<T>> task) {
        return CompletableFuture.completedFuture(null).thenComposeAsync(unused -> runWhenAvailable(center, radius, task), executor);
    }

    private <T> CompletableFuture<T> runWhenAvailable(ChunkPos center, int radius, Supplier<CompletableFuture<T>> task) {
        CompletableFuture<Void> released;
        synchronized (writers) {
            for (int x = center.x - radius; x <= center.x + radius; x++) {
                for (int z = center.z - radius; z <= center.z + radius; z++) {
                    var busy = writers.get(ChunkPos.asLong(x, z));
                    if (busy != null) {
                        // Reserve nothing while waiting. Other chunks in the footprint may change owners.
                        return busy.thenComposeAsync(unused -> runWhenAvailable(center, radius, task), executor);
                    }
                }
            }
            released = new CompletableFuture<>();
            for (int x = center.x - radius; x <= center.x + radius; x++) {
                for (int z = center.z - radius; z <= center.z + radius; z++) {
                    writers.put(ChunkPos.asLong(x, z), released);
                }
            }
        }

        // thenCompose captures synchronous throws as well as failures of the returned future.
        return CompletableFuture.completedFuture(null).thenCompose(unused -> task.get()).whenComplete((result, failure) -> {
            synchronized (writers) {
                for (int x = center.x - radius; x <= center.x + radius; x++) {
                    for (int z = center.z - radius; z <= center.z + radius; z++) {
                        writers.remove(ChunkPos.asLong(x, z));
                    }
                }
            }
            released.complete(null);
        });
    }
}
