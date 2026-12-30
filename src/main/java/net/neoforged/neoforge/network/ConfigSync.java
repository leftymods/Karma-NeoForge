/*
 * Copyright (c) Forge Development LLC and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.network;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.client.Minecraft;
import net.neoforged.fml.config.ConfigTracker;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.config.ModConfigs;
import net.neoforged.neoforge.network.payload.ConfigFilePayload;
import org.jetbrains.annotations.ApiStatus;

@ApiStatus.Internal
public final class ConfigSync {
    private record CachedConfig(long size, long mtimeMs, byte[] bytes) {}

    private static final ConcurrentHashMap<Path, CachedConfig> CACHE = new ConcurrentHashMap<>();

    private ConfigSync() {}

    public static void clearCache() {
        CACHE.clear();
    }

    public static List<ConfigFilePayload> syncConfigs() {
        return ModConfigs.getConfigSet(ModConfig.Type.SERVER).stream().map(mc -> {
            String fileName = mc.getFileName();
            Path path = mc.getFullPath().toAbsolutePath().normalize();
            try {
                long size = Files.size(path);
                FileTime ft = Files.getLastModifiedTime(path);
                long mtime = ft.toMillis();
                CachedConfig cached = CACHE.get(path);
                if (cached != null && cached.size == size && cached.mtimeMs == mtime) {
                    return new ConfigFilePayload(fileName, cached.bytes);
                }
                byte[] bytes = Files.readAllBytes(path);
                CACHE.put(path, new CachedConfig(size, mtime, bytes));
                return new ConfigFilePayload(fileName, bytes);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }).toList();
    }

    public static void receiveSyncedConfig(final byte[] contents, final String fileName) {
        if (!Minecraft.getInstance().isLocalServer()) {
            Optional.ofNullable(ModConfigs.getFileMap().get(fileName)).ifPresent(mc -> ConfigTracker.INSTANCE.acceptSyncedConfig(mc, contents));
        }
    }
}
