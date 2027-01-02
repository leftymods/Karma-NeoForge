package net.neoforged.neoforge.client.gui;

import java.util.List;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.neoforged.neoforge.internal.KarmaBetaConfig;

/**
 * Startup notice displayed on TitleScreen for test builds.
 * Uses the native Minecraft 1.21.1 open menu layout (no boxed card) straight over the blurred panorama,
 * matching ConfirmScreen / AlertScreen / BackupConfirmScreen.
 */
public final class KarmaBetaNoticeScreen extends Screen {
    private static final String LINE_BUILD = "Эта версия — тестовый билд.";
    private static final String LINE_UNSTABLE = "Некоторые функции могут работать нестабильно.";
    private static final String LINE_JDK = "§eKarma JDK 21 скачана: karma-jdk/jdk-21.0.14-karma/bin/javaw.exe";
    private static final String LINE_RESTART_HINT = "§7(Для бета-функций требуется перезапуск игры)";

    private final Screen parent;
    private final boolean initialBeta;
    private Checkbox betaCheckbox;
    private boolean karmaJdkReady;
    private List<FormattedCharSequence> titleLines = List.of();
    private List<FormattedCharSequence> buildLines = List.of();
    private List<FormattedCharSequence> unstableLines = List.of();
    private List<FormattedCharSequence> jdkLines = List.of();
    private List<FormattedCharSequence> hintLines = List.of();
    private int titleY;
    private int buildY;
    private int unstableY;
    private int jdkY;
    private int hintY;

    public KarmaBetaNoticeScreen(Screen parent) {
        super(Component.literal("Тестовый билд KarmaNeoForge"));
        this.parent = parent;
        this.initialBeta = KarmaBetaConfig.isBetaEnabled();
    }

    @Override
    protected void init() {
        this.karmaJdkReady = this.minecraft != null
                && this.minecraft.gameDirectory != null
                && !System.getProperty("java.version", "").startsWith("21.0.14")
                && net.neoforged.neoforge.client.KarmaClientDefaults.installedJavaExecutable(this.minecraft.gameDirectory.toPath()) != null;

        int cx = this.width / 2;
        int maxW = Math.max(80, this.width - 20);
        int lineH = this.font.lineHeight + 2;

        this.titleLines = this.font.split(Component.literal("§e§l" + this.title.getString()), maxW);
        this.buildLines = this.font.split(Component.literal(LINE_BUILD), maxW);
        this.unstableLines = this.font.split(Component.literal(LINE_UNSTABLE), maxW);
        this.jdkLines = this.karmaJdkReady ? this.font.split(Component.literal(LINE_JDK), maxW) : List.of();
        this.hintLines = this.font.split(Component.literal(LINE_RESTART_HINT), maxW);

        Component cbLabel = Component.literal("Включить бета-функции (хотсвап модов)");
        int cbWidth = Math.min(maxW, 24 + this.font.width(cbLabel));
        int cbH = Math.max(17, lineH * Math.max(1, this.font.split(cbLabel, Math.max(40, maxW - 24)).size()));

        int totalH = this.titleLines.size() * lineH + 10
                + this.buildLines.size() * lineH + 3
                + this.unstableLines.size() * lineH + 3
                + (this.jdkLines.isEmpty() ? 0 : this.jdkLines.size() * lineH + 5)
                + cbH + 6
                + this.hintLines.size() * lineH + 10
                + 20;

        int y = Math.max(8, (this.height - totalH) / 2);
        this.titleY = y;
        y += this.titleLines.size() * lineH + 10;
        this.buildY = y;
        y += this.buildLines.size() * lineH + 3;
        this.unstableY = y;
        y += this.unstableLines.size() * lineH + 3;
        if (!this.jdkLines.isEmpty()) {
            this.jdkY = y;
            y += this.jdkLines.size() * lineH + 5;
        }
        int cbY = y;
        betaCheckbox = Checkbox.builder(cbLabel, this.font)
                .pos(cx - cbWidth / 2, cbY)
                .maxWidth(maxW)
                .selected(KarmaBetaConfig.isBetaEnabled())
                .build();
        addRenderableWidget(betaCheckbox);
        y += cbH + 6;
        this.hintY = y;
        y += this.hintLines.size() * lineH + 10;

        int gap = 8;
        int btnW = Math.min(150, Math.max(60, (maxW - gap) / 2));
        int totalW = btnW * 2 + gap;
        int left = cx - totalW / 2;
        addRenderableWidget(Button.builder(Component.literal("Ок"), b -> confirm(false))
                .bounds(left, y, btnW, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Не показывать снова"), b -> confirm(true))
                .bounds(left + btnW + gap, y, btnW, 20).build());
    }

    private void confirm(boolean hideForever) {
        boolean chosen = betaCheckbox != null && betaCheckbox.selected();
        KarmaBetaConfig.saveAll(chosen, hideForever);
        if (this.minecraft != null) {
            if (chosen != initialBeta && this.minecraft.getToasts() != null) {
                this.minecraft.getToasts().addToast(SystemToast.multiline(
                        this.minecraft,
                        SystemToast.SystemToastId.PERIODIC_NOTIFICATION,
                        Component.literal("KarmaNeoForge"),
                        Component.literal("Изменение бета-функций применится после перезапуска игры.")
                ));
            }
            this.minecraft.setScreen(parent);
        }
    }

    private void drawLines(GuiGraphics g, List<FormattedCharSequence> lines, int cx, int startY, int color) {
        int lineH = this.font.lineHeight + 2;
        for (int i = 0; i < lines.size(); i++) {
            g.drawCenteredString(this.font, lines.get(i), cx, startY + i * lineH, color);
        }
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        super.render(g, mouseX, mouseY, partialTick);
        int cx = this.width / 2;
        drawLines(g, this.titleLines, cx, this.titleY, 0xFFFFFF);
        drawLines(g, this.buildLines, cx, this.buildY, 0xFFFFFF);
        drawLines(g, this.unstableLines, cx, this.unstableY, 0xAAAAAA);
        if (this.karmaJdkReady && !this.jdkLines.isEmpty()) {
            drawLines(g, this.jdkLines, cx, this.jdkY, 0xFFFFFF);
        }
        drawLines(g, this.hintLines, cx, this.hintY, 0xAAAAAA);
    }

    @Override
    public boolean shouldCloseOnEsc() {
        return true;
    }

    @Override
    public void onClose() {
        if (this.minecraft != null) {
            this.minecraft.setScreen(parent);
        }
    }
}
