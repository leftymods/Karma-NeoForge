package net.neoforged.neoforge.client.gui;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.internal.KarmaBetaConfig;

/**
 * Client settings screen for Karma experimental/beta features (hot-swap mod manager toggle).
 */
public final class KarmaExperimentalSettingsScreen extends Screen {
    private final Screen parent;
    private final boolean initialBeta;
    private final boolean initialCustomJava;
    private final boolean initialVulkan;
    private final boolean initialFerrite;
    private boolean beta;
    private boolean customJava;
    private boolean vulkan;
    private boolean ferrite;
    private String zinkBadge;
    private String cachedStatusLine = "";
    private long lastStatusUpdateMs = 0L;

    public KarmaExperimentalSettingsScreen(Screen parent) {
        super(Component.literal("Karma — Экспериментальные настройки"));
        this.parent = parent;
        this.initialBeta = KarmaBetaConfig.isBetaEnabled();
        this.initialCustomJava = KarmaBetaConfig.isCustomJavaEnabled();
        this.initialVulkan = KarmaBetaConfig.isVulkanEnabled();
        this.initialFerrite = KarmaBetaConfig.isFerriteModeEnabled();
        this.beta = this.initialBeta;
        this.customJava = this.initialCustomJava;
        this.vulkan = this.initialVulkan;
        this.ferrite = this.initialFerrite;
    }

    @Override
    protected void init() {
        int cx = this.width / 2;
        int cy = this.height / 2;

        addRenderableWidget(Button.builder(
                        Component.literal("Бета-функции (хотсвап модов): " + (beta ? "§aВКЛ" : "§cВЫКЛ")),
                        b -> {
                            beta = !beta;
                            KarmaBetaConfig.setBetaEnabled(beta);
                            rebuildWidgets();
                        })
                .bounds(cx - 140, cy - 42, 280, 20).build());

        addRenderableWidget(Button.builder(
                        Component.literal("Кастомная Java / Rust-рантайм: " + (customJava ? "§aВКЛ" : "§cВЫКЛ")),
                        b -> {
                            customJava = !customJava;
                            KarmaBetaConfig.setCustomJavaEnabled(customJava);
                            rebuildWidgets();
                        })
                .bounds(cx - 140, cy - 18, 280, 20).build());

        if (zinkBadge == null) {
            if (!net.neoforged.neoforge.internal.KarmaVulkanBackend.isSystemVulkanAvailable()) {
                zinkBadge = " §8[нет Vulkan]";
            } else if (this.minecraft != null && this.minecraft.gameDirectory != null
                    && net.neoforged.neoforge.internal.KarmaVulkanBackend.isZinkRuntimeInstalled(this.minecraft.gameDirectory.toPath())) {
                zinkBadge = " §7[Zink готов]";
            } else {
                zinkBadge = " §e[нет DLL]";
            }
        }

        addRenderableWidget(Button.builder(
                        Component.literal("Vulkan (Zink): " + (vulkan ? "§aВКЛ" : "§cВЫКЛ") + zinkBadge),
                        b -> {
                            vulkan = !vulkan;
                            KarmaBetaConfig.setVulkanEnabled(vulkan);
                            rebuildWidgets();
                        })
                .bounds(cx - 140, cy + 6, 280, 20).build());

        addRenderableWidget(Button.builder(
                        Component.literal("Ferrite-режим памяти (встроенный): " + (ferrite ? "§aВКЛ" : "§cВЫКЛ")),
                        b -> {
                            ferrite = !ferrite;
                            KarmaBetaConfig.setFerriteModeEnabled(ferrite);
                            rebuildWidgets();
                        })
                .bounds(cx - 140, cy + 30, 280, 20).build());

        addRenderableWidget(Button.builder(
                        Component.literal("Снова показывать предупреждение при запуске"),
                        b -> KarmaBetaConfig.setNoticeHidden(false))
                .bounds(cx - 140, cy + 54, 280, 20).build());

        addRenderableWidget(Button.builder(Component.literal("Готово"), b -> onClose())
                .bounds(cx - 100, cy + 82, 200, 20).build());
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        super.render(g, mouseX, mouseY, partialTick);
        int cx = this.width / 2;
        int cy = this.height / 2;
        g.drawCenteredString(this.font, this.title, cx, cy - 82, 0xFFFFFF);
        if (beta != initialBeta || customJava != initialCustomJava || vulkan != initialVulkan || ferrite != initialFerrite) {
            g.drawCenteredString(this.font, "§eТребуется перезагрузка игры для применения изменений.", cx, cy - 62, 0xFFFFFF);
        } else if (net.neoforged.neoforge.client.KarmaClientDefaults.wasZinkInstalledThisRun()) {
            g.drawCenteredString(this.font, "§aVulkan (Zink) установлен — перезапустите игру для активации.", cx, cy - 62, 0xFFFFFF);
        } else {
            long now = System.currentTimeMillis();
            if (now - lastStatusUpdateMs > 500L) {
                lastStatusUpdateMs = now;
                String backend = net.neoforged.neoforge.internal.KarmaVulkanBackend.activeStatusLabel();
                String rust = net.neoforged.neoforge.internal.KarmaRustRuntime.isLoaded() ? "§aRust" : "§7Java";
                String mem = net.neoforged.neoforge.internal.KarmaMemoryOptimizer.statusSummary();
                cachedStatusLine = "§7" + backend + " | " + rust + " §7| " + mem;
            }
            g.drawCenteredString(this.font, cachedStatusLine, cx, cy - 62, 0xCCCCCC);
        }
    }

    @Override
    public void onClose() {
        if (this.minecraft != null) {
            this.minecraft.setScreen(parent);
        }
    }
}
