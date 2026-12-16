/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.storage.IOWorker;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

class ChunkReadTest {
    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void pendingAndStoredChunksKeepTheirOwnData(@TempDir Path root) throws Exception {
        var worker = new IOWorker(new RegionStorageInfo("test", Level.OVERWORLD, "chunk"), root, false) {};
        var positions = IntStream.range(0, 64).mapToObj(i -> new ChunkPos(-1 - i % 8, -1 - i / 8)).toList();
        try (worker) {
            for (var pos : positions) {
                var data = new CompoundTag();
                data.putLong("pos", pos.toLong());
                data.putInt("DataVersion", pos.equals(positions.getFirst()) ? 3000 : 4000);
                worker.store(pos, data);
            }
            var pending = worker.loadAsync(positions.getLast());
            worker.synchronize(true).join();
            assertThat(pending.join().orElseThrow().getLong("pos")).isEqualTo(positions.getLast().toLong());
            var reads = positions.stream().map(worker::loadAsync).toList();
            for (int i = 0; i < positions.size(); i++) {
                assertThat(reads.get(i).join().orElseThrow().getLong("pos")).isEqualTo(positions.get(i).toLong());
            }
            assertThat(worker.isOldChunkAround(positions.getFirst(), 0)).isTrue();
            assertThat(worker.isOldChunkAround(positions.getLast(), 0)).isFalse();
        }
        assertThat(worker.loadAsync(positions.getFirst())).isCompletedExceptionally();
    }
}
