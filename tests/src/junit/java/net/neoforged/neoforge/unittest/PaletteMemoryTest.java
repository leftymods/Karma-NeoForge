/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import net.minecraft.core.IdMapper;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.junit.jupiter.api.Test;

class PaletteMemoryTest {
    @Test
    void uniformSectionsExpandWithoutChangingOtherCells() {
        var ids = new IdMapper<String>();
        ids.add("air");
        ids.add("stone");
        for (var strategy : new PalettedContainer.Strategy[] { PalettedContainer.Strategy.SECTION_STATES, PalettedContainer.Strategy.SECTION_BIOMES }) {
            var section = new PalettedContainer<>(ids, "air", strategy);
            var uniform = section.pack(ids, strategy);
            assertThat(uniform.paletteEntries()).containsExactly("air");
            assertThat(uniform.storage()).isEmpty();
            var values = new ArrayList<String>();
            section.getAll(values::add);
            assertThat(values).containsExactly("air");
            section.set(1, 0, 0, "stone");
            assertThat(section.get(0, 0, 0)).isEqualTo("air");
            assertThat(section.get(1, 0, 0)).isEqualTo("stone");
            assertThat(section.get(3, 3, 3)).isEqualTo("air");
        }
    }

    @Test
    void reusingIndicesCannotOverwriteAnEarlierSave() {
        var ids = new IdMapper<String>();
        ids.add("air");
        ids.add("stone");
        var strategy = PalettedContainer.Strategy.SECTION_STATES;
        var section = new PalettedContainer<>(ids, "air", strategy);
        section.set(1, 0, 0, "stone");
        var first = section.pack(ids, strategy);
        section.set(2, 0, 0, "stone");
        var second = section.pack(ids, strategy);
        var oldData = new SimpleBitStorage(4, 4096, first.storage().orElseThrow().toArray());
        var newData = new SimpleBitStorage(4, 4096, second.storage().orElseThrow().toArray());
        assertThat(first.paletteEntries().get(oldData.get(1))).isEqualTo("stone");
        assertThat(first.paletteEntries().get(oldData.get(2))).isEqualTo("air");
        assertThat(second.paletteEntries().get(newData.get(2))).isEqualTo("stone");
    }
}
