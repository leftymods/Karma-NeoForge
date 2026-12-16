/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.PackLocationInfo;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.PathPackResources;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.server.packs.resources.ResourceFilterSection;
import net.neoforged.neoforge.resource.PackMetadataReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PackDiscoveryTest {
    private static PackLocationInfo location(String name) {
        return new PackLocationInfo(name, Component.literal(name), PackSource.DEFAULT, Optional.empty());
    }

    @Test
    void metadataSnapshotEndsAtReload(@TempDir Path root) throws IOException {
        try (var pack = new PathPackResources(location("test"), root)) {
            var file = root.resolve("pack.mcmeta");
            var missing = PackMetadataReader.open(pack);
            Files.writeString(file, "{\"filter\":{\"block\":[]}}");
            var loaded = PackMetadataReader.open(pack);
            Files.writeString(file, "{}");
            assertThat(missing.get(ResourceFilterSection.TYPE)).isNull();
            assertThat(loaded.get(ResourceFilterSection.TYPE)).isNotNull();
            assertThat(PackMetadataReader.open(pack).get(ResourceFilterSection.TYPE)).isNull();
        }
    }

    @Test
    void filterWithoutOwnNamespaceKeepsPackOrder(@TempDir Path root) throws IOException {
        var lower = root.resolve("lower");
        var higher = root.resolve("higher");
        var filter = Files.createDirectory(root.resolve("filter"));
        Files.writeString(filter.resolve("pack.mcmeta"), """
                {"filter":{"block":[{"namespace":"example","path":"hidden"}]}}
                """);
        for (Path pack : List.of(lower, higher)) {
            var folder = Files.createDirectories(pack.resolve("assets/example"));
            Files.writeString(folder.resolve("hidden"), "filtered");
            Files.writeString(folder.resolve("visible"), "visible");
        }
        var first = new PathPackResources(location("lower"), lower) {
            int scans;

            @Override
            public Set<String> getNamespaces(PackType type) {
                scans++;
                return super.getNamespaces(type);
            }
        };
        try (var resources = new MultiPackResourceManager(PackType.CLIENT_RESOURCES, List.of(
                first, new PathPackResources(location("filter"), filter), new PathPackResources(location("higher"), higher)))) {
            assertThat(first.scans).isEqualTo(1);
            assertThat(resources.getResourceStack(ResourceLocation.fromNamespaceAndPath("example", "hidden")))
                    .extracting(resource -> resource.sourcePackId()).containsExactly("higher");
            assertThat(resources.getResourceStack(ResourceLocation.fromNamespaceAndPath("example", "visible")))
                    .extracting(resource -> resource.sourcePackId()).containsExactly("lower", "higher");
        }
    }
}
