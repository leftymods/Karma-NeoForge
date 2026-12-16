/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import org.junit.jupiter.api.Test;

class BlockStateTransitionTest {
    @Test
    void changingOnePropertyPreservesAllOtherValues() {
        for (var block : List.of(Blocks.OAK_STAIRS, Blocks.REDSTONE_WIRE, Blocks.WHEAT)) {
            for (var state : block.getStateDefinition().getPossibleStates()) {
                for (var property : state.getProperties()) {
                    checkTransitions(state, property);
                }
            }
        }
    }

    private static <T extends Comparable<T>> void checkTransitions(BlockState state, Property<T> property) {
        for (T value : property.getPossibleValues()) {
            var changed = state.setValue(property, value);
            assertThat(changed.getValue(property)).isEqualTo(value);
            assertThat(changed.setValue(property, state.getValue(property))).isSameAs(state);
            assertThat(state.trySetValue(property, value)).isSameAs(changed);
            for (var other : state.getProperties()) {
                if (other != property) {
                    assertThat(changed.getValue(other)).isEqualTo(state.getValue(other));
                }
            }
        }
    }
}
