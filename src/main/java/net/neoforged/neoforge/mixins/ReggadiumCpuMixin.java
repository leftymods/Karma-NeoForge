/*
 * Copyright (c) Forge Development LLC and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.mixins;

import com.sun.management.OperatingSystemMXBean;
import java.util.concurrent.CompletableFuture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Pseudo
@Mixin(targets = "com.reggarf.mods.reggadium.extra.SystemPerformanceTracker", remap = false)
abstract class ReggadiumCpuMixin {
    @Unique
    private static CompletableFuture<Double> karma$pendingCpu;
    @Unique
    private static double karma$lastCpu = -1.0;

    // Reggadium calls this every 500 ms on the render thread. Never queue a second poll.
    @Redirect(method = "update()V", at = @At(value = "INVOKE", target = "Lcom/sun/management/OperatingSystemMXBean;getProcessCpuLoad()D"), require = 0)
    private static double karma$processCpu(OperatingSystemMXBean bean) {
        if (karma$pendingCpu == null || karma$pendingCpu.isDone()) {
            if (karma$pendingCpu != null) {
                double sample = karma$pendingCpu.getNow(-1.0);
                if (sample >= 0.0) karma$lastCpu = sample;
            }
            karma$pendingCpu = CompletableFuture.supplyAsync(() -> {
                double process = bean.getProcessCpuLoad();
                return process >= 0.0 ? process : bean.getCpuLoad();
            }).exceptionally(error -> -1.0);
        }
        return karma$lastCpu;
    }

    // The worker already handles the fallback. A negative value leaves the HUD unchanged.
    @Redirect(method = "update()V", at = @At(value = "INVOKE", target = "Lcom/sun/management/OperatingSystemMXBean;getCpuLoad()D"), require = 0)
    private static double karma$systemCpu(OperatingSystemMXBean bean) {
        return karma$pendingCpu == null ? bean.getCpuLoad() : karma$lastCpu;
    }
}
