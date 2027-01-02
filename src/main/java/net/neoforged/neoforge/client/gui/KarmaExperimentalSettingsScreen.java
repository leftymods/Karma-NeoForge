package net.neoforged.neoforge.client.gui;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.internal.KarmaBetaConfig;

/**
 * Client settings screen for Karma experimental/beta features
 * (hot-swap mod manager, Rust native runtime, Ferrite-mode memory optimizer, and Nvidium-style renderer).
 */
public final class KarmaExperimentalSettingsScreen extends Screen {
    private final Screen parent;
    private boolean beta;
    private boolean customJava;
    private boolean ferrite;
    private boolean nvidium;
    private int regionKeepDistance;
    private String cachedStatusLine1 = "";
    private String cachedStatusLine2 = "";
    private boolean noticeResetConfirmed = false;
    private long lastStatusUpdateMs = 0L;

    public KarmaExperimentalSettingsScreen(Screen parent) {
        super(Component.literal("Karma — Экспериментальные настройки"));
        this.parent = parent;
        this.beta = KarmaBetaConfig.isBetaEnabled();
        this.customJava = KarmaBetaConfig.isCustomJavaEnabled();
        this.ferrite = KarmaBetaConfig.isFerriteModeEnabled();
        this.nvidium = KarmaBetaConfig.isNvidiumEnabled();
        this.regionKeepDistance = KarmaBetaConfig.getRegionKeepDistance();
    }

    private Component betaLabel() {
        return Component.literal("Бета-функции (хотсвап модов): " + (beta ? "§aВКЛ" : "§cВЫКЛ"));
    }

    private Component customJavaLabel() {
        return Component.literal("Кастомная Java / Rust-рантайм: " + (customJava ? "§aВКЛ" : "§cВЫКЛ"));
    }

    private Component ferriteLabel() {
        return Component.literal("Ferrite-режим памяти: " + (ferrite ? "§aВКЛ" : "§cВЫКЛ"));
    }

    private Component nvidiumLabel() {
        String tierLabel = net.neoforged.neoforge.client.render.KarmaRenderCapabilities.executionTier().name().replace("TIER_", "T");
        return Component.literal("Nvidium: " + (nvidium ? "§aВКЛ" : "§cВЫКЛ") + " §7[" + tierLabel + "]");
    }

    private Component keepDistLabel() {
        return Component.literal("Кэш: " + (regionKeepDistance > 0 ? ("§a" + regionKeepDistance + "ч") : "§7ВЫКЛ"));
    }

    private static int nextKeepDistance(int cur) {
        return switch (cur) {
            case 0 -> 32;
            case 32 -> 48;
            case 48 -> 64;
            case 64 -> 96;
            default -> 0;
        };
    }

    @Override
    protected void init() {
        int cx = this.width / 2;
        int top = Math.max(8, (this.height - 190) / 2);
        int y0 = top + 40;
        int step = 22;

        addRenderableWidget(Button.builder(
                        betaLabel(),
                        b -> {
                            beta = !beta;
                            KarmaBetaConfig.setBetaEnabled(beta);
                            b.setMessage(betaLabel());
                        })
                .bounds(cx - 140, y0, 280, 20).build());

        addRenderableWidget(Button.builder(
                        customJavaLabel(),
                        b -> {
                            customJava = !customJava;
                            KarmaBetaConfig.setCustomJavaEnabled(customJava);
                            b.setMessage(customJavaLabel());
                        })
                .tooltip(Tooltip.create(Component.literal("Применится после перезапуска игры.")))
                .bounds(cx - 140, y0 + step, 280, 20).build());

        addRenderableWidget(Button.builder(
                        ferriteLabel(),
                        b -> {
                            ferrite = !ferrite;
                            KarmaBetaConfig.setFerriteModeEnabled(ferrite);
                            b.setMessage(ferriteLabel());
                        })
                .bounds(cx - 140, y0 + step * 2, 280, 20).build());

        Button nvidiumBtn = addRenderableWidget(Button.builder(
                        nvidiumLabel(),
                        b -> {
                            nvidium = !nvidium;
                            KarmaBetaConfig.setNvidiumEnabled(nvidium);
                            net.neoforged.neoforge.client.render.KarmaTerrainBackend.setEnabled(nvidium);
                            if (this.minecraft != null && this.minecraft.levelRenderer != null && this.minecraft.level != null) {
                                this.minecraft.levelRenderer.allChanged();
                            }
                            lastStatusUpdateMs = 0L;
                            b.setMessage(nvidiumLabel());
                        })
                .tooltip(Tooltip.create(Component.literal("На Intel/старых GPU — Tier 0 BaseVertex; на RTX/новых — MDI/AZDO. При ошибке GL — автооткат.")))
                .bounds(cx - 140, y0 + step * 3, 184, 20).build());
        nvidiumBtn.active = !net.neoforged.neoforge.client.render.KarmaTerrainBackend.wasFallbackTripped();

        addRenderableWidget(Button.builder(
                        keepDistLabel(),
                        b -> {
                            regionKeepDistance = nextKeepDistance(regionKeepDistance);
                            KarmaBetaConfig.setRegionKeepDistance(regionKeepDistance);
                            b.setMessage(keepDistLabel());
                        })
                .tooltip(Tooltip.create(Component.literal("Удерживать посещённые регионы 8x4x8 в VRAM за пределами дистанции сервера (до 512 МБ).")))
                .bounds(cx + 48, y0 + step * 3, 92, 20).build());

        Button resetNoticeBtn = addRenderableWidget(Button.builder(
                        Component.literal(noticeResetConfirmed ? "§aПредупреждение снова будет показано" : "Снова показывать предупреждение при запуске"),
                        b -> {
                            KarmaBetaConfig.setNoticeHidden(false);
                            noticeResetConfirmed = true;
                            b.setMessage(Component.literal("§aПредупреждение снова будет показано"));
                            b.active = false;
                        })
                .bounds(cx - 140, y0 + step * 4, 280, 20).build());
        resetNoticeBtn.active = KarmaBetaConfig.isNoticeHidden();

        addRenderableWidget(Button.builder(Component.literal("Готово"), b -> onClose())
                .bounds(cx - 100, y0 + step * 5 + 4, 200, 20).build());
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        super.render(g, mouseX, mouseY, partialTick);
        int cx = this.width / 2;
        int top = Math.max(8, (this.height - 190) / 2);
        g.drawCenteredString(this.font, this.title, cx, top, 0xFFFFFF);

        long now = System.currentTimeMillis();
        if (now - lastStatusUpdateMs > 500L) {
            lastStatusUpdateMs = now;
            String terrain = net.neoforged.neoforge.client.render.KarmaTerrainBackend.statusLabel();
            String rust = net.neoforged.neoforge.internal.KarmaRustRuntime.isLoaded() ? "§aRust" : "§7Java";
            cachedStatusLine1 = "§fOpenGL §7| " + terrain + " | " + rust;
            cachedStatusLine2 = "§7" + net.neoforged.neoforge.internal.KarmaMemoryOptimizer.statusSummary();
        }
        g.drawCenteredString(this.font, cachedStatusLine1, cx, top + 14, 0xCCCCCC);
        g.drawCenteredString(this.font, cachedStatusLine2, cx, top + 26, 0xAAAAAA);
    }

    @Override
    public void onClose() {
        if (this.minecraft != null) {
            this.minecraft.setScreen(parent);
        }
    }
}
