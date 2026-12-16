/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.PathFinder;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import org.junit.jupiter.api.Test;

class PathFinderTest {
    @Test
    void failedSearchAlwaysReleasesEvaluator() {
        var evaluator = new WalkNodeEvaluator() {
            int completed;

            @Override
            public void prepare(PathNavigationRegion region, Mob mob) {}

            @Override
            public Node getStart() {
                if (completed == 0) {
                    return null;
                }
                throw new IllegalStateException("test failure");
            }

            @Override
            public void done() {
                completed++;
            }
        };
        var finder = new PathFinder(evaluator, 32);
        assertThat(finder.findPath(null, null, Set.of(BlockPos.ZERO), 16, 0, 1)).isNull();
        assertThat(evaluator.completed).isOne();
        assertThatThrownBy(() -> finder.findPath(null, null, Set.of(BlockPos.ZERO), 16, 0, 1))
                .isInstanceOf(IllegalStateException.class).hasMessage("test failure");
        assertThat(evaluator.completed).isEqualTo(2);
    }
}
