/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */
package net.neoforged.neoforge.client.gui;

import java.util.Locale;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.client.KarmaUpdateChecker;

/** Single OTA v2 window: ask, show live progress/speed/ETA/savings + Cancel, then offer restart or copy error. */
public class KarmaUpdateScreen extends Screen {
    private static final int BAR_WIDTH = 260;
    private static final int BAR_HEIGHT = 12;
    private final TitleScreen parent;
    private Button primary;
    private Button secondary;
    private KarmaUpdateChecker.Result shown;
    private KarmaUpdateChecker.Progress shownProgress;
    private boolean copiedError = false;
    private double smoothedBps = 0.0;
    private String lastSpeedPhase = "";

    public KarmaUpdateScreen(TitleScreen parent, KarmaUpdateChecker.Result update) {
        super(Component.literal("Обновление Karma"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        this.rebuild();
    }

    private void rebuild() {
        this.clearWidgets();
        var result = KarmaUpdateChecker.result();
        int y = this.height / 2 + 64;
        if (result.status() == KarmaUpdateChecker.Status.CHECKING) {
            this.secondary = Button.builder(Component.literal("Закрыть"), b -> this.onClose())
                    .bounds(this.width / 2 - 75, y, 150, 20).build();
            this.addRenderableWidget(this.secondary);
            return;
        }
        if (result.status() == KarmaUpdateChecker.Status.DOWNLOADING) {
            boolean cancelling = KarmaUpdateChecker.isCancelRequested();
            this.secondary = Button.builder(Component.literal(cancelling ? "Отмена..." : "Отмена"), b -> {
                KarmaUpdateChecker.cancel();
                this.rebuild();
            }).bounds(this.width / 2 - 75, y, 150, 20).build();
            this.secondary.active = !cancelling;
            this.addRenderableWidget(this.secondary);
            return;
        }
        if (result.status() == KarmaUpdateChecker.Status.READY) {
            this.primary = Button.builder(Component.literal("Выйти и установить"), b -> this.minecraft.stop()).bounds(this.width / 2 - 155, y, 150, 20).build();
            this.secondary = Button.builder(Component.literal("Позже"), b -> this.onClose()).bounds(this.width / 2 + 5, y, 150, 20).build();
        } else if (result.status() == KarmaUpdateChecker.Status.FAILED) {
            this.primary = Button.builder(Component.literal("Повторить"), b -> {
                copiedError = false;
                KarmaUpdateChecker.retry(this.minecraft.gameDirectory.toPath());
                this.rebuild();
            }).bounds(this.width / 2 - 155, y, 98, 20).build();
            Button copyBtn = Button.builder(Component.literal(copiedError ? "Скопировано" : "Копировать"), b -> {
                String err = result.statusText() != null ? result.statusText() : "Ошибка загрузки обновления";
                if (this.minecraft != null) this.minecraft.keyboardHandler.setClipboard(err);
                copiedError = true;
                this.rebuild();
            }).bounds(this.width / 2 - 49, y, 98, 20).build();
            this.addRenderableWidget(copyBtn);
            this.secondary = Button.builder(Component.literal("Закрыть"), b -> this.onClose()).bounds(this.width / 2 + 57, y, 98, 20).build();
        } else {
            this.primary = Button.builder(Component.literal("Установить сейчас"), b -> {
                copiedError = false;
                KarmaUpdateChecker.downloadAndApply(this.minecraft.gameDirectory.toPath());
                this.rebuild();
            }).bounds(this.width / 2 - 155, y, 150, 20).build();
            this.secondary = Button.builder(Component.literal("Не сейчас"), b -> this.onClose()).bounds(this.width / 2 + 5, y, 150, 20).build();
        }
        this.primary.active = this.secondary.active = true;
        this.addRenderableWidget(this.primary);
        this.addRenderableWidget(this.secondary);
    }

    @Override
    public void tick() {
        var result = KarmaUpdateChecker.result();
        var progress = KarmaUpdateChecker.progress();
        if (result.status() == KarmaUpdateChecker.Status.DOWNLOADING) {
            String phase = progress.phase() == null ? "" : progress.phase();
            if (!phase.equals(this.lastSpeedPhase)) {
                this.lastSpeedPhase = phase;
                this.smoothedBps = progress.bytesPerSec() > 0 ? progress.bytesPerSec() : 0.0;
            } else if (progress.bytesPerSec() > 0) {
                double raw = progress.bytesPerSec();
                this.smoothedBps = this.smoothedBps <= 0.0 ? raw : (this.smoothedBps * 0.8 + raw * 0.2);
            } else if (!"download".equals(phase) && !"delta".equals(phase)) {
                this.smoothedBps = 0.0;
            }
        } else {
            this.lastSpeedPhase = "";
            this.smoothedBps = 0.0;
        }
        if (!result.equals(this.shown) || !progress.equals(this.shownProgress)) {
            boolean statusChanged = !result.equals(this.shown);
            this.shown = result;
            this.shownProgress = progress;
            if (statusChanged) this.rebuild();
        }
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        super.render(graphics, mouseX, mouseY, partialTick);
        var result = KarmaUpdateChecker.result();
        var progress = KarmaUpdateChecker.progress();
        int cx = this.width / 2;
        int y = this.height / 2 - 60;
        graphics.drawCenteredString(this.font, this.title, cx, y, 0xFFFFFF);
        y += 18;
        String latest = result.latest() == null ? "" : result.latest();
        if (result.status() == KarmaUpdateChecker.Status.CHECKING) {
            graphics.drawCenteredString(this.font, Component.literal("Проверка обновлений...").withStyle(ChatFormatting.GRAY), cx, y, 0xFFFFFF);
        } else if (result.status() == KarmaUpdateChecker.Status.DOWNLOADING) {
            graphics.drawCenteredString(this.font, Component.literal("Загрузка " + latest).withStyle(ChatFormatting.GRAY), cx, y, 0xFFFFFF);
            y += 20;
            drawBar(graphics, cx, y, progress);
            y += 18;
            var labelLines = this.font.split(Component.literal(progress.label()).withStyle(ChatFormatting.GRAY), Math.min(340, this.width - 40));
            for (int i = 0; i < Math.min(2, labelLines.size()); i++) {
                graphics.drawCenteredString(this.font, labelLines.get(i), cx, y, 0xA0A0A0);
                y += 10;
            }
            y += 2;
            int percent = Math.round(progress.fraction() * 100);
            long displayBps = progress.bytesPerSec() > 0
                    ? Math.round(this.smoothedBps > 0.0 ? this.smoothedBps : progress.bytesPerSec())
                    : 0L;
            String stats = buildStatsLine(percent, progress, displayBps);
            graphics.drawCenteredString(this.font, Component.literal(stats).withStyle(ChatFormatting.DARK_GRAY), cx, y, 0xCCCCCC);
            if (progress.deltaSavedBytes() > 0) {
                y += 12;
                graphics.drawCenteredString(this.font,
                        Component.literal("Экономия дельты (KDL): " + formatBytes(progress.deltaSavedBytes())).withStyle(ChatFormatting.GREEN),
                        cx, y, 0x55FF55);
            }
        } else if (result.status() == KarmaUpdateChecker.Status.READY) {
            graphics.drawCenteredString(this.font, Component.literal("Karma " + latest + " загружена").withStyle(ChatFormatting.GREEN), cx, y, 0xFFFFFF);
            y += 12;
            graphics.drawCenteredString(this.font, Component.literal("После выхода запустите игру снова.").withStyle(ChatFormatting.GRAY), cx, y, 0xA0A0A0);
        } else if (result.status() == KarmaUpdateChecker.Status.FAILED) {
            graphics.drawCenteredString(this.font, Component.literal("Не удалось загрузить обновление").withStyle(ChatFormatting.RED), cx, y, 0xFFFFFF);
            y += 14;
            if (result.statusText() != null) {
                var errLines = this.font.split(Component.literal(result.statusText()).withStyle(ChatFormatting.GRAY), Math.min(340, this.width - 40));
                for (int i = 0; i < Math.min(3, errLines.size()); i++) {
                    graphics.drawCenteredString(this.font, errLines.get(i), cx, y, 0xA0A0A0);
                    y += 11;
                }
            }
        } else {
            graphics.drawCenteredString(this.font, Component.literal("Доступна Karma " + latest).withStyle(ChatFormatting.WHITE), cx, y, 0xFFFFFF);
            y += 12;
            if (result.deltaAvailable()) {
                graphics.drawCenteredString(this.font, Component.literal("Используется сжатая дельта KDL2 (Zstd) + докачка Range.").withStyle(ChatFormatting.GRAY), cx, y, 0xA0A0A0);
                y += 12;
            }
            graphics.drawCenteredString(this.font, Component.literal("Изменения вступят в силу после перезапуска.").withStyle(ChatFormatting.GRAY), cx, y, 0xA0A0A0);
        }
    }

    private static String buildStatsLine(int percent, KarmaUpdateChecker.Progress p, long displayBps) {
        StringBuilder sb = new StringBuilder();
        sb.append(percent).append('%');
        if (p.bytesTotal() > 0) {
            sb.append(" • ").append(formatBytes(p.bytesDone())).append(" / ").append(formatBytes(p.bytesTotal()));
        }
        if (displayBps > 0) {
            sb.append(" • ").append(formatBytes(displayBps)).append("/с");
            if (p.bytesTotal() > p.bytesDone()) {
                long etaSec = (p.bytesTotal() - p.bytesDone()) / displayBps;
                sb.append(" • ~").append(etaSec < 60 ? (etaSec + "с") : ((etaSec / 60) + "м " + (etaSec % 60) + "с"));
            }
        }
        return sb.toString();
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " Б";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.0f КБ", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.2f МБ", bytes / (1024.0 * 1024.0));
    }

    private void drawBar(GuiGraphics graphics, int cx, int y, KarmaUpdateChecker.Progress progress) {
        int left = cx - BAR_WIDTH / 2;
        graphics.fill(left - 1, y - 1, left + BAR_WIDTH + 1, y + BAR_HEIGHT + 1, 0xFF000000);
        graphics.fill(left, y, left + BAR_WIDTH, y + BAR_HEIGHT, 0xFF303030);
        int filled = Math.round(BAR_WIDTH * Math.max(0f, Math.min(1f, progress.fraction())));
        if (filled > 0) {
            graphics.fill(left, y, left + filled, y + BAR_HEIGHT, 0xFF5AA85A);
        }
    }

    @Override
    public void onClose() {
        this.minecraft.setScreen(this.parent);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public boolean shouldCloseOnEsc() {
        return KarmaUpdateChecker.result().status() != KarmaUpdateChecker.Status.DOWNLOADING;
    }
}
