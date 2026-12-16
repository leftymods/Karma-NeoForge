/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.resource;

import java.io.IOException;
import net.minecraft.server.packs.FilePackResources;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.PathPackResources;
import net.minecraft.server.packs.metadata.MetadataSectionSerializer;
import net.minecraft.server.packs.resources.ResourceMetadata;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Nullable;

/** Reads the sections of one primary pack during discovery. Never retained across reloads. */
@ApiStatus.Internal
public final class PackMetadataReader {
    private static final Logger LOGGER = LogManager.getLogger();
    private final PackResources pack;
    @Nullable
    private final ResourceMetadata metadata;

    private PackMetadataReader(PackResources pack, @Nullable ResourceMetadata metadata) {
        this.pack = pack;
        this.metadata = metadata;
    }

    public static PackMetadataReader open(PackResources pack) throws IOException {
        // Custom packs (including subclasses) may synthesize sections without a pack.mcmeta.
        if (pack.getClass() != PathPackResources.class && pack.getClass() != FilePackResources.class) {
            return new PackMetadataReader(pack, null);
        }
        var source = pack.getRootResource("pack.mcmeta");
        if (source == null) return new PackMetadataReader(pack, ResourceMetadata.EMPTY);
        try (var input = source.get()) {
            return new PackMetadataReader(pack, ResourceMetadata.fromJsonStream(input));
        } catch (RuntimeException exception) {
            LOGGER.error("Invalid pack.mcmeta in {}", pack.packId(), exception);
            return new PackMetadataReader(pack, ResourceMetadata.EMPTY);
        }
    }

    @Nullable
    public <T> T get(MetadataSectionSerializer<T> serializer) throws IOException {
        if (metadata == null) return pack.getMetadataSection(serializer);
        try {
            return metadata.getSection(serializer).orElse(null);
        } catch (RuntimeException exception) {
            LOGGER.error("Invalid {} metadata in {}", serializer.getMetadataSectionName(), pack.packId(), exception);
            return null;
        }
    }
}
