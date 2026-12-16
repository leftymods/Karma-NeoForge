package net.neoforged.neoforge.client.gui;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.Nullable;
import net.minecraft.CrashReport;
import net.minecraft.ReportType;
import net.minecraft.Util;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;

@OnlyIn(Dist.CLIENT)
public class KarmaCrashScreen extends Screen {
    private static final Pattern MIXIN_MOD_PATTERN = Pattern.compile("from mod ([a-z0-9_\\-]+)");
    private static final Pattern MIXIN_NAME_PATTERN = Pattern.compile("Mixin \\[([^\\]]+)\\]");

    private final CrashReport report;
    @Nullable
    private final Path savedFile;
    private final String titleLine;
    private final List<String> possibleCauses;
    private final List<String> errorLines;
    private boolean copiedToClipboard;

    public KarmaCrashScreen(CrashReport report, @Nullable Path savedFile) {
        super(Component.literal("Ох, кажется, Майнкрафт крашнулся!"));
        this.report = report;
        this.savedFile = savedFile;
        this.titleLine = report.getTitle() != null ? report.getTitle() : "Непредвиденная ошибка";
        this.possibleCauses = analyzePossibleCauses(report);
        this.errorLines = extractErrorSummary(report);
    }

    private static List<String> analyzePossibleCauses(CrashReport report) {
        Set<String> mods = new LinkedHashSet<>();
        Set<String> hints = new LinkedHashSet<>();
        Throwable current = report.getException();
        int depth = 0;
        while (current != null && depth++ < 16) {
            String msg = current.getMessage();
            String cls = current.getClass().getName();
            if (current instanceof OutOfMemoryError) {
                hints.add("Нехватка оперативной памяти (OutOfMemoryError) — увеличь -Xmx или закрой лишние программы.");
            }
            if (cls.contains("Mixin") || (msg != null && (msg.contains("Mixin") || msg.contains("mixin")))) {
                hints.add("Конфликт Mixin-мода с другой модификацией или версией загрузчика.");
            }
            if (msg != null) {
                Matcher modMatcher = MIXIN_MOD_PATTERN.matcher(msg);
                while (modMatcher.find()) {
                    mods.add(modMatcher.group(1));
                }
                Matcher mixinMatcher = MIXIN_NAME_PATTERN.matcher(msg);
                while (mixinMatcher.find()) {
                    hints.add("Mixin: " + mixinMatcher.group(1));
                }
            }
            for (StackTraceElement el : current.getStackTrace()) {
                String c = el.getClassName();
                if (!c.startsWith("net.minecraft.")
                    && !c.startsWith("net.neoforged.")
                    && !c.startsWith("java.")
                    && !c.startsWith("jdk.")
                    && !c.startsWith("sun.")
                    && !c.startsWith("com.mojang.")
                    && !c.startsWith("org.lwjgl.")
                    && !c.startsWith("org.spongepowered.")
                    && !c.startsWith("cpw.mods.")
                    && !c.startsWith("it.unimi.")
                    && !c.startsWith("com.google.")) {
                    String[] parts = c.split("\\.");
                    String shortPkg = parts.length >= 3 ? parts[0] + "." + parts[1] + "." + parts[2] : c;
                    mods.add(shortPkg);
                    if (mods.size() >= 6) {
                        break;
                    }
                }
            }
            current = current.getCause();
        }

        List<String> result = new ArrayList<>();
        if (!mods.isEmpty()) {
            result.add("Подозреваемые моды/пакеты: " + String.join(", ", mods));
        }
        result.addAll(hints);
        if (result.isEmpty()) {
            result.add("Внутренняя ошибка игры или несовместимость модов (подробности в краш-репорте).");
        }
        return result;
    }

    private static List<String> extractErrorSummary(CrashReport report) {
        List<String> lines = new ArrayList<>();
        Throwable root = report.getException();
        if (root != null) {
            Throwable deepest = root;
            int depth = 0;
            while (deepest.getCause() != null && depth++ < 16) {
                deepest = deepest.getCause();
            }
            String header = deepest.getClass().getSimpleName()
                + (deepest.getMessage() != null ? ": " + deepest.getMessage() : "");
            lines.add(header);
            StackTraceElement[] trace = deepest.getStackTrace();
            int limit = Math.min(trace.length, 5);
            for (int i = 0; i < limit; i++) {
                lines.add("  at " + trace[i].toString());
            }
        }
        return lines;
    }

    @Override
    protected void init() {
        int centerX = this.width / 2;
        int bottomY = this.height - 46;

        this.addRenderableWidget(
            Button.builder(Component.literal("В главное меню"), btn -> {
                if (this.minecraft != null) {
                    this.minecraft.setScreen(new TitleScreen());
                }
            }).bounds(centerX - 155, bottomY, 150, 20).build()
        );

        this.addRenderableWidget(
            Button.builder(Component.literal("Скопировать ошибку"), btn -> {
                if (this.minecraft != null) {
                    this.minecraft.keyboardHandler.setClipboard(this.report.getFriendlyReport(ReportType.CRASH));
                    this.copiedToClipboard = true;
                }
            }).bounds(centerX + 5, bottomY, 150, 20).build()
        );

        if (this.savedFile != null) {
            this.addRenderableWidget(
                Button.builder(Component.literal("Открыть файл краш-репорта"), btn -> {
                    Util.getPlatform().openFile(this.savedFile.toFile());
                }).bounds(centerX - 100, bottomY + 24, 200, 20).build()
            );
        }
    }

    @Override
    public boolean shouldCloseOnEsc() {
        return false;
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        this.renderBackground(graphics, mouseX, mouseY, partialTick);

        int centerX = this.width / 2;
        int panelWidth = Math.min(this.width - 32, 520);
        int left = centerX - panelWidth / 2;
        int right = centerX + panelWidth / 2;
        int top = 18;
        int bottom = this.height - 56;

        // Dark translucent crash card with red accent border
        graphics.fill(left, top, right, bottom, 0xCC16161C);
        graphics.fill(left, top, right, top + 3, 0xFFE04848);
        graphics.fill(left, bottom - 1, right, bottom, 0xFF444455);

        int y = top + 12;
        graphics.drawCenteredString(this.font, "§c§lОх, кажется, Майнкрафт крашнулся!", centerX, y, 0xFFFFFF);
        y += 14;
        graphics.drawCenteredString(this.font, "§7Karma NeoForge перехватил вылет — перезапускать игру не нужно.", centerX, y, 0xCCCCCC);
        y += 18;

        int maxTextWidth = panelWidth - 24;
        graphics.drawString(this.font, "§eОписание: §f" + trimToWidth(this.titleLine, maxTextWidth - 65), left + 12, y, 0xFFFFFF);
        y += 14;

        graphics.drawString(this.font, "§6Возможные причины:", left + 12, y, 0xFFFFFF);
        y += 12;
        for (String cause : this.possibleCauses) {
            if (y > bottom - 56) break;
            for (var formatted : this.font.split(Component.literal("• " + cause), maxTextWidth)) {
                if (y > bottom - 56) break;
                graphics.drawString(this.font, formatted, left + 16, y, 0xFFDD99);
                y += 10;
            }
        }

        y += 6;
        if (y < bottom - 34) {
            graphics.drawString(this.font, "§cТехнические детали:", left + 12, y, 0xFFFFFF);
            y += 12;
            for (String errLine : this.errorLines) {
                if (y > bottom - 26) break;
                graphics.drawString(this.font, trimToWidth(errLine, maxTextWidth), left + 16, y, 0xCCCCCC);
                y += 10;
            }
        }

        if (this.savedFile != null) {
            String pathText = "§8Краш-репорт: " + this.savedFile.getFileName().toString();
            graphics.drawString(this.font, trimToWidth(pathText, maxTextWidth), left + 12, bottom - 14, 0x999999);
        }
        if (this.copiedToClipboard) {
            graphics.drawCenteredString(this.font, "§aОшибка скопирована в буфер обмена!", centerX, this.height - 54, 0x55FF55);
        }

        super.render(graphics, mouseX, mouseY, partialTick);
    }

    private String trimToWidth(String text, int maxWidth) {
        if (this.font.width(text) <= maxWidth) {
            return text;
        }
        String trimmed = this.font.plainSubstrByWidth(text, Math.max(16, maxWidth - 10));
        return trimmed + "...";
    }
}
