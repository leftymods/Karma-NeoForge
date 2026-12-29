package net.neoforged.neoforge.client.gui;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.internal.KarmaBetaConfig;

/**
 * Startup warning banner displayed on TitleScreen for test builds, with a toggle for beta hot-swap features.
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

        betaCheckbox = Checkbox.builder(
                        Component.literal("Включить бета-функции (хотсвап модов, треб. перезагрузка)"),
                        this.font)
                .pos(cx - 150, cy + 4)
                .selected(KarmaBetaConfig.isBetaEnabled())
                .build();
        addRenderableWidget(betaCheckbox);

        addRenderableWidget(Button.builder(Component.literal("Ок"), b -> confirm(false))
                .bounds(cx - 150, cy + 36, 100, 20).build());

        addRenderableWidget(Button.builder(Component.literal("Ок и не показывать снова"), b -> confirm(true))
                .bounds(cx - 42, cy + 36, 192, 20).build());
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
        g.fill(0, 0, this.width, this.height, 0xCC101520);
        int cx = this.width / 2;
        int cy = this.height / 2;
        g.fill(cx - 170, cy - 64, cx + 170, cy + 70, 0xF0202838);
        g.fill(cx - 170, cy - 64, cx + 170, cy - 62, 0xFFE6A23C);
        g.drawCenteredString(this.font, "§e⚠ " + this.title.getString(), cx, cy - 48, 0xFFFFFF);
        g.drawCenteredString(this.font, "Эта версия — тестовый билд.", cx, cy - 28, 0xFFFFFF);
        g.drawCenteredString(this.font, "Некоторые функции могут работать нестабильно.", cx, cy - 14, 0xCCCCCC);
        super.render(g, mouseX, mouseY, partialTick);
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
