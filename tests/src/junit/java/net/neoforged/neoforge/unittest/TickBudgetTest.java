/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import net.minecraft.Util;
import net.minecraft.core.BlockPos;
import net.minecraft.util.profiling.InactiveProfiler;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;
import org.junit.jupiter.api.Test;

class TickBudgetTest {
    @Test
    void untouchedChunksKeepDeadlinesWhenOnlyOneTickFits() {
        var ticks = new LevelTicks<String>(key -> true, () -> InactiveProfiler.INSTANCE);
        var actual = new ArrayList<String>();
        var left = new BlockPos(-1, 0, -1);
        var right = new BlockPos(16, 0, 16);
        ticks.addContainer(new ChunkPos(left), new LevelChunkTicks<>());
        ticks.addContainer(new ChunkPos(right), new LevelChunkTicks<>());
        ticks.schedule(new ScheduledTick<>("first", left, 1, 0));
        ticks.schedule(new ScheduledTick<>("second", right, 1, 1));
        ticks.schedule(new ScheduledTick<>("third", left, 1, 2));
        ticks.schedule(new ScheduledTick<>("later", right, 10, 3));

        ticks.tick(1, 0, (pos, type) -> actual.add(type));
        assertThat(ticks.count()).isEqualTo(4);
        for (int time = 2; time <= 5; time++) {
            ticks.tick(time, 1, (pos, type) -> actual.add(type));
        }
        assertThat(actual).containsExactly("first", "second", "third");
        ticks.schedule(new ScheduledTick<>("inserted", right, 6, 4));
        ticks.tick(6, 1, (pos, type) -> actual.add(type));
        ticks.tick(10, 1, (pos, type) -> actual.add(type));
        assertThat(actual).containsExactly("first", "second", "third", "inserted", "later");
        assertThat(ticks.count()).isZero();
    }

    @Test
    void largeBacklogIsNeverDrainedAndReinserted() {
        var ticks = new LevelTicks<String>(key -> true, () -> InactiveProfiler.INSTANCE);
        var chunk = new LevelChunkTicks<String>() {
            int polls;

            @Override
            public ScheduledTick<String> poll() {
                polls++;
                return super.poll();
            }
        };
        ticks.addContainer(new ChunkPos(0, 0), chunk);
        int size = 65536;
        for (int i = 0; i < size; i++) {
            ticks.schedule(new ScheduledTick<>("test", new BlockPos(i & 15, i >> 8, (i >> 4) & 15), 1, i));
        }
        var executed = new ArrayList<BlockPos>();
        for (int time = 1; time <= size / 128 && ticks.count() > 0; time++) {
            int previous = executed.size();
            ticks.tick(time, size, (pos, type) -> executed.add(pos), Util.getNanos() + 50_000_000L);
            assertThat(executed.size() - previous).isBetween(1, 4096);
            assertThat(chunk.polls).isEqualTo(executed.size());
            assertThat(ticks.count() + executed.size()).isEqualTo(size);
        }
        assertThat(executed).hasSize(size).doesNotHaveDuplicates();
    }

    @Test
    void clearingQueuedAreaInvalidatesMembership() {
        var ticks = new LevelTicks<String>(key -> true, () -> InactiveProfiler.INSTANCE);
        ticks.addContainer(new ChunkPos(0, 0), new LevelChunkTicks<>());
        var removed = new BlockPos(1, 0, 0);
        ticks.schedule(new ScheduledTick<>("test", BlockPos.ZERO, 1, 0));
        ticks.schedule(new ScheduledTick<>("test", removed, 1, 1));
        ticks.tick(1, 2, (pos, type) -> {
            assertThat(pos).isEqualTo(BlockPos.ZERO);
            assertThat(ticks.willTickThisTick(removed, type)).isTrue();
            ticks.clearArea(new BoundingBox(1, 0, 0, 1, 0, 0));
            assertThat(ticks.willTickThisTick(removed, type)).isFalse();
        });
        assertThat(ticks.count()).isZero();
    }

    @Test
    void overdueTicksRemainScheduledInOrder() {
        var ticks = new LevelTicks<String>(key -> true, () -> InactiveProfiler.INSTANCE);
        ticks.addContainer(new ChunkPos(0, 0), new LevelChunkTicks<>());
        var expected = new ArrayList<BlockPos>();
        var actual = new ArrayList<BlockPos>();
        for (int i = 0; i < 256; i++) {
            var pos = new BlockPos(i % 16, 0, i / 16);
            expected.add(pos);
            ticks.schedule(new ScheduledTick<>("test", pos, 1, i));
        }
        ticks.tick(1, 65536, (pos, type) -> actual.add(pos), Util.getNanos() - 1);
        assertThat(actual).hasSize(128);
        assertThat(ticks.count()).isEqualTo(128);
        ticks.tick(2, 65536, (pos, type) -> actual.add(pos));
        assertThat(actual).containsExactlyElementsOf(expected);
        assertThat(ticks.count()).isZero();
    }
}
