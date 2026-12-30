/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */
package net.neoforged.neoforge.client.gui;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.client.KarmaUpdateChecker;

/** Single OTA window: ask, then show download/apply progress, then offer restart. */
public class KarmaUpdateScreen extends Screen {
    private static final int BAR_WIDTH = 260;
    private static final int BAR_HEIGHT = 12;
    private final KarmaUpdateChecker.Result update;
    private final TitleScreen parent;
    private Button primary;
    private Button secondary;
    private KarmaUpdateChecker.Result shown;
    private KarmaUpdateChecker.Progress shownProgress;

    public KarmaUpdateScreen(TitleScreen parent, KarmaUpdateChecker.Result update) {
        super(Component.literal("Обновление Karma"));
        this.parent = parent;
        this.update = update;
    }

    @Override
    protected void init() {
        this.rebuild();
    }

    private void rebuild() {
        this.clearWidgets();
        var result = KarmaUpdateChecker.result();
        int y = this.height / 2 + 40;
        if (result.status() == KarmaUpdateChecker.Status.DOWNLOADING || result.status() == KarmaUpdateChecker.Status.CHECKING) {
            return; // progress only, buttons appear when done
        }
        if (result.status() == KarmaUpdateChecker.Status.READY) {
            this.primary = Button.builder(Component.literal("Выйти и установить"), b -> this.minecraft.stop()).bounds(this.width / 2 - 155, y, 150, 20).build();
            this.secondary = Button.builder(Component.literal("Позже"), b -> this.onClose()).bounds(this.width / 2 + 5, y, 150, 20).build();
        } else if (result.status() == KarmaUpdateChecker.Status.FAILED) {
            this.primary = Button.builder(Component.literal("Повторить"), b -> {
                KarmaUpdateChecker.retry(this.minecraft.gameDirectory.toPath());
                this.rebuild();
            }).bounds(this.width / 2 - 155, y, 150, 20).build();
            this.secondary = Button.builder(Component.literal("Закрыть"), b -> this.onClose()).bounds(this.width / 2 + 5, y, 150, 20).build();
        } else {
            this.primary = Button.builder(Component.literal("Установить сейчас"), b -> {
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
        if (!result.equals(this.shown) || !progress.equals(this.shownProgress)) {
            boolean statusChanged = !result.equals(this.shown);
            this.shown = result;
            this.shownProgress = progress;
            if (statusChanged) this.rebuild();
        }
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        // super.render already draws the screen background in 1.21.1; calling renderBackground twice
        // doubled the translucent overlay alpha and worsened DWM transparency under Zink.
        super.render(graphics, mouseX, mouseY, partialTick);
        var result = KarmaUpdateChecker.result();
        var progress = KarmaUpdateChecker.progress();
        int cx = this.width / 2;
        int y = this.height / 2 - 40;
        graphics.drawCenteredString(this.font, this.title, cx, y, 0xFFFFFF);
        y += 20;
        String latest = result.latest() == null ? "" : result.latest();
        if (result.status() == KarmaUpdateChecker.Status.CHECKING) {
            graphics.drawCenteredString(this.font, Component.literal("Проверка обновлений...").withStyle(ChatFormatting.GRAY), cx, y, 0xFFFFFF);
        } else if (result.status() == KarmaUpdateChecker.Status.DOWNLOADING) {
            graphics.drawCenteredString(this.font, Component.literal("Загрузка " + latest).withStyle(ChatFormatting.GRAY), cx, y, 0xFFFFFF);
            y += 28;
            drawBar(graphics, cx, y, progress);
            y += 20;
            graphics.drawCenteredString(this.font, Component.literal(progress.label()).withStyle(ChatFormatting.GRAY), cx, y, 0xA0A0A0);
            y += 12;
            int percent = Math.round(progress.fraction() * 100);
            graphics.drawCenteredString(this.font, Component.literal(percent + "%").withStyle(ChatFormatting.DARK_GRAY), cx, y, 0xFFFFFF);
        } else if (result.status() == KarmaUpdateChecker.Status.READY) {
            graphics.drawCenteredString(this.font, Component.literal("Karma " + latest + " загружена").withStyle(ChatFormatting.GREEN), cx, y, 0xFFFFFF);
            y += 12;
            graphics.drawCenteredString(this.font, Component.literal("После выхода запустите игру снова.").withStyle(ChatFormatting.GRAY), cx, y, 0xA0A0A0);
        } else if (result.status() == KarmaUpdateChecker.Status.FAILED) {
            graphics.drawCenteredString(this.font, Component.literal("Не удалось загрузить обновление").withStyle(ChatFormatting.RED), cx, y, 0xFFFFFF);
            y += 12;
            if (result.statusText() != null) {
                graphics.drawCenteredString(this.font, Component.literal(result.statusText()).withStyle(ChatFormatting.GRAY), cx, y, 0xA0A0A0);
            }
        } else {
            graphics.drawCenteredString(this.font, Component.literal("Доступна Karma " + latest).withStyle(ChatFormatting.WHITE), cx, y, 0xFFFFFF);
            y += 12;
            graphics.drawCenteredString(this.font, Component.literal("Если дельта недоступна, скачаем полный файл.").withStyle(ChatFormatting.GRAY), cx, y, 0xA0A0A0);
            y += 12;
            graphics.drawCenteredString(this.font, Component.literal("Изменения вступят в силу после перезапуска.").withStyle(ChatFormatting.GRAY), cx, y, 0xA0A0A0);
        }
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
