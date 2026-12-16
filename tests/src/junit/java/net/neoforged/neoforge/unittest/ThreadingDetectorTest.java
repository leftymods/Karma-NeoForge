/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.minecraft.ReportedException;
import net.minecraft.util.ThreadingDetector;
import org.junit.jupiter.api.Test;

class ThreadingDetectorTest {
    @Test
    void nestedReleaseKeepsTheOuterLock() {
        var detector = new ThreadingDetector("test");
        detector.checkAndLock();
        detector.checkAndLock();
        detector.checkAndUnlock();
        assertThatThrownBy(() -> CompletableFuture.runAsync(detector::checkAndLock).join())
                .isInstanceOf(CompletionException.class).hasCauseInstanceOf(ReportedException.class);
        detector.checkAndUnlock();
        CompletableFuture.runAsync(() -> {
            detector.checkAndLock();
            detector.checkAndUnlock();
        }).join();
    }

    @Test
    void onlyTheOwnerCanRelease() {
        var detector = new ThreadingDetector("test");
        detector.checkAndLock();
        assertThatThrownBy(() -> CompletableFuture.runAsync(detector::checkAndUnlock).join())
                .isInstanceOf(CompletionException.class).hasCauseInstanceOf(IllegalStateException.class);
        detector.checkAndUnlock();
        assertThatThrownBy(detector::checkAndUnlock).isInstanceOf(IllegalStateException.class);
    }
}
