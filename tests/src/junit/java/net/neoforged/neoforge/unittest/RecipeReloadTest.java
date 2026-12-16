/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.util.profiling.InactiveProfiler;
import net.minecraft.world.item.crafting.RecipeManager;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RecipeReloadTest {
    @ParameterizedTest
    @ValueSource(ints = { 2, 64 })
    void errorsReportedOnlyForTheCurrentReload(int size) {
        var manager = new RecipeManager(RegistryAccess.EMPTY) {
            void load(Map<ResourceLocation, JsonElement> entries) {
                apply(entries, ResourceManager.Empty.INSTANCE, InactiveProfiler.INSTANCE);
            }
        };
        var entries = new LinkedHashMap<ResourceLocation, JsonElement>();
        for (int i = 0; i < size - 2; i++) {
            entries.put(ResourceLocation.withDefaultNamespace("_metadata" + i), new JsonObject());
        }
        var valid = ResourceLocation.withDefaultNamespace("valid");
        var invalid = ResourceLocation.withDefaultNamespace("invalid");
        entries.put(valid, JsonParser.parseString("{\"type\":\"minecraft:crafting_special_repairitem\"}"));
        entries.put(invalid, new JsonObject());
        manager.load(entries);
        assertThat(manager.hadErrorsLoading()).isTrue();
        assertThat(manager.byKey(valid)).isPresent();
        assertThat(manager.byKey(invalid)).isEmpty();

        entries.remove(invalid);
        entries.put(ResourceLocation.withDefaultNamespace("_ignored"), new JsonObject());
        manager.load(entries);
        assertThat(manager.hadErrorsLoading()).isFalse();
        assertThat(manager.getRecipes()).hasSize(1);
    }
}
