/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.ItemOverrides;
import net.minecraft.client.renderer.block.model.ItemTransforms;
import net.minecraft.client.resources.model.MultiPartBakedModel;
import net.minecraft.client.resources.model.SimpleBakedModel;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.neoforge.client.RenderTypeGroup;
import net.neoforged.neoforge.client.model.IQuadTransformer;
import org.apache.commons.lang3.tuple.Pair;
import org.junit.jupiter.api.Test;

class ModelIsolationTest {
    @Test
    void transformingACopyDoesNotChangeTheOriginal() {
        var original = new BakedQuad(new int[4 * IQuadTransformer.STRIDE], 0, Direction.UP, null, true, false);
        IQuadTransformer transformer = quad -> quad.getVertices()[0] = 42;
        var transformed = transformer.process(original);

        assertThat(transformed.getVertices()[0]).isEqualTo(42);
        assertThat(original.getVertices()[0]).isZero();
        assertThat(transformed.hasAmbientOcclusion()).isFalse();
    }

    @Test
    void changingSelectorsDoesNotCorruptSharedModelData() {
        var child = new SimpleBakedModel(List.of(), Map.of(), true, true, true, null, ItemTransforms.NO_TRANSFORMS, ItemOverrides.EMPTY, RenderTypeGroup.EMPTY);
        var model = new MultiPartBakedModel(List.of(Pair.of(state -> true, child)));
        var state = Blocks.STONE.defaultBlockState();
        var other = Blocks.DIRT.defaultBlockState();
        model.getSelectors(other);
        model.getSelectors(state).clear();

        assertThat(model.getSelectors(other).get(0)).isTrue();
        assertThat(model.getSelectors(state).get(0)).isTrue();
    }
}
