package net.neoforged.neoforge.client.gui;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.internal.KarmaBetaConfig;

/**
 * Startup notice displayed on TitleScreen for test builds.
 * Uses the native Minecraft 1.21.1 open menu layout (no boxed card) straight over the blurred panorama,
 * matching ConfirmScreen / AlertScreen / BackupConfirmScreen.
 */
public final class KarmaBetaNoticeScreen extends Screen {
    private final Screen parent;
    private final boolean initialBeta;
    private Checkbox betaCheckbox;

    public KarmaBetaNoticeScreen(Screen parent) {
        super(Component.literal("Тестовый билд Karma NeoForge"));
        this.parent = parent;
        this.initialBeta = KarmaBetaConfig.isBetaEnabled();
    }

    @Override
    protected void init() {
        int cx = this.width / 2;
        int cy = this.height / 2;

        Component cbLabel = Component.literal("Включить бета-функции (хотсвап модов)");
        int cbWidth = 24 + this.font.width(cbLabel);
        betaCheckbox = Checkbox.builder(cbLabel, this.font)
                .pos(cx - cbWidth / 2, cy + 6)
                .selected(KarmaBetaConfig.isBetaEnabled())
                .build();
        addRenderableWidget(betaCheckbox);

        // Vanilla ConfirmScreen button spacing: two balanced buttons centered horizontally
        int totalW = 308;
        int left = cx - totalW / 2;
        int btnY = cy + 38;
        addRenderableWidget(Button.builder(Component.literal("Ок"), b -> confirm(false))
                .bounds(left, btnY, 150, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Не показывать снова"), b -> confirm(true))
                .bounds(left + 158, btnY, 150, 20).build());
    }

    private void confirm(boolean hideForever) {
        boolean chosen = betaCheckbox != null && betaCheckbox.selected();
        KarmaBetaConfig.saveAll(chosen, hideForever);
        if (chosen != initialBeta && this.minecraft.gui != null) {
            this.minecraft.gui.getChat().addMessage(Component.literal(
                    "§e[Karma] Изменение бета-функций применится после перезапуска игры."));
        }
        this.minecraft.setScreen(parent);
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        super.render(g, mouseX, mouseY, partialTick);
        int cx = this.width / 2;
        int cy = this.height / 2;
        g.drawCenteredString(this.font, "§e§l" + this.title.getString(), cx, cy - 52, 0xFFFFFF);
        g.drawCenteredString(this.font, "Эта версия — тестовый билд.", cx, cy - 30, 0xFFFFFF);
        g.drawCenteredString(this.font, "Некоторые функции могут работать нестабильно.", cx, cy - 16, 0xAAAAAA);
        if (net.neoforged.neoforge.client.KarmaClientDefaults.wasZinkInstalledThisRun()) {
            g.drawCenteredString(this.font, "§aVulkan (Zink) установлен — перезапустите игру для активации.", cx, cy - 4, 0xFFFFFF);
        } else if (this.minecraft != null
                && !System.getProperty("java.version", "").startsWith("21.0.14")
                && net.neoforged.neoforge.client.KarmaClientDefaults.installedJavaExecutable(this.minecraft.gameDirectory.toPath()) != null) {
            g.drawCenteredString(this.font, "§eKarma JDK 21 скачана: karma-jdk/jdk-21.0.14-karma/bin/javaw.exe", cx, cy - 4, 0xFFFFFF);
        }
        g.drawCenteredString(this.font, "§7(Для бета-функций требуется перезагрузка)", cx, cy + 26, 0xAAAAAA);
    }

    @Override
    public boolean shouldCloseOnEsc() {
        return true;
    }

    @Override
    public void onClose() {
        this.minecraft.setScreen(parent);
    }
}
