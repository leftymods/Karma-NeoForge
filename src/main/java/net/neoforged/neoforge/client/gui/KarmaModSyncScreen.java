package net.neoforged.neoforge.client.gui;

import com.mojang.blaze3d.platform.NativeImage;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.internal.KarmaHotReload;
import net.neoforged.neoforge.internal.KarmaModManifest;
import net.neoforged.neoforge.internal.KarmaModrinthClient;

/**
 * Mandatory, dedicated mod-update screen shown whenever a client's mods differ from the server manifest.
 * Blocks gameplay interaction (ESC disabled, no bypass button) until synced, displays a live progress bar,
 * verifies SHA-512, and automatically reloads resources when done.
 */
public final class KarmaModSyncScreen extends Screen {
    private static final String[] FOX_SHEETS = {
        "fox_berries.png", "fox_flip.png", "fox_sleep.png", "fox_chase.png", "fox_running.png"
    };
    private static final int FOX_FRAMES = 28;
    private static String lastFox = "";

    private final Screen parent;
    private final KarmaModManifest serverManifest;
    private final KarmaModManifest.Diff diff;
    private volatile String status;
    private volatile String currentMod = "";
    private volatile float progress = 0f;
    private volatile boolean syncing = false;
    private volatile boolean done = false;
    private volatile boolean needsRestart = false;
    private volatile boolean failed = false;
    private ResourceLocation foxTextureId;
    private int foxTexW = 256;
    private int foxTexH = 3584;

    public KarmaModSyncScreen(Screen parent, KarmaModManifest serverManifest, KarmaModManifest.Diff diff, String status) {
        super(Component.literal("Обновление модов сервера"));
        this.parent = parent;
        this.serverManifest = serverManifest;
        this.diff = diff;
        this.status = status == null || status.isBlank()
                ? "Требуется скачать обновления, чтобы продолжить игру."
                : status;
    }

    @Override
    protected void init() {
        int cx = this.width / 2;
        int bottom = this.height - 54;

        if (!done) {
            Button syncBtn = Button.builder(
                    Component.literal(failed ? "Повторить загрузку" : (syncing ? "Обновление..." : "Скачать и обновить")),
                    b -> {
                        if (!syncing && !done) startSync();
                    }
            ).bounds(cx - 110, bottom, 220, 20).build();
            syncBtn.active = !syncing;
            addRenderableWidget(syncBtn);

            // Allow only disconnecting/quitting if the player declines the required server mod update.
            addRenderableWidget(Button.builder(Component.literal("Выйти с сервера"), b -> disconnectToTitle())
                    .bounds(cx - 110, bottom + 24, 220, 20).build());
        } else if (needsRestart) {
            addRenderableWidget(Button.builder(Component.literal("Выйти из игры (применить моды)"), b -> this.minecraft.stop())
                    .bounds(cx - 120, bottom, 240, 20).build());
        } else {
            addRenderableWidget(Button.builder(Component.literal("Продолжить"), b -> this.minecraft.setScreen(parent))
                    .bounds(cx - 100, bottom, 200, 20).build());
        }

        // Start syncing automatically so players don't have to click twice.
        if (foxTextureId == null) {
            loadRandomFoxTexture();
        }
        if (!syncing && !done && !failed) {
            startSync();
        }
    }

    private void loadRandomFoxTexture() {
        try {
            ClassLoader cl = KarmaModSyncScreen.class.getClassLoader();
            java.util.List<String> pool = new java.util.ArrayList<>();
            for (String s : FOX_SHEETS) {
                if (!s.equals(lastFox) && cl.getResource(s) != null) pool.add(s);
            }
            if (pool.isEmpty()) {
                for (String s : FOX_SHEETS) {
                    if (cl.getResource(s) != null) pool.add(s);
                }
            }
            if (pool.isEmpty()) return;
            String picked = pool.get(new Random().nextInt(pool.size()));
            lastFox = picked;
            try (InputStream in = cl.getResourceAsStream(picked)) {
                if (in == null) return;
                NativeImage img = NativeImage.read(in);
                foxTexW = img.getWidth();
                foxTexH = img.getHeight();
                DynamicTexture dyn = new DynamicTexture(img);
                foxTextureId = this.minecraft.getTextureManager().register("karma_sync_fox", dyn);
            }
        } catch (Exception ignored) {
        }
    }

    private void disconnectToTitle() {
        if (this.minecraft.level != null) {
            this.minecraft.level.disconnect();
        }
        this.minecraft.disconnect();
    }

    private void startSync() {
        syncing = true;
        failed = false;
        progress = 0.02f;
        status = "Подготовка загрузки модов...";
        rebuildWidgets();
        Path modsDir = Minecraft.getInstance().gameDirectory.toPath().resolve("mods");
        CompletableFuture.runAsync(() -> {
            try {
                int total = Math.max(1, diff.toDownload().size() + diff.toEnable().size() + diff.toDisable().size());
                int step = 0;
                boolean restart = false;

                for (KarmaModManifest.ModEntry entry : diff.toDownload()) {
                    step++;
                    final int s = step;
                    Minecraft.getInstance().execute(() -> {
                        currentMod = entry.name() + (entry.version().isEmpty() ? "" : " " + entry.version());
                        status = "Скачивание (" + s + "/" + total + "): " + currentMod;
                        progress = Math.min(0.85f, (s - 0.5f) / total * 0.85f);
                    });
                    KarmaModrinthClient.downloadVerified(entry, modsDir);
                    Path jarPath = modsDir.resolve(entry.fileName());
                    KarmaHotReload.ReloadKind kind = KarmaHotReload.classifyJar(jarPath);
                    if (kind == KarmaHotReload.ReloadKind.RESTART_REQUIRED) {
                        restart = true;
                    } else if (!KarmaHotReload.loadModJarLive(jarPath) && kind != KarmaHotReload.ReloadKind.RESOURCES_ONLY) {
                        restart = true;
                    }
                    final float doneFrac = (float) s / total * 0.85f;
                    Minecraft.getInstance().execute(() -> progress = doneFrac);
                }

                for (KarmaModManifest.ModEntry entry : diff.toEnable()) {
                    step++;
                    Path disabled = modsDir.resolve(entry.fileName() + ".disabled");
                    Path active = modsDir.resolve(entry.fileName());
                    if (Files.isRegularFile(disabled)) {
                        Files.move(disabled, active, StandardCopyOption.REPLACE_EXISTING);
                        if (KarmaHotReload.classifyJar(active) == KarmaHotReload.ReloadKind.RESTART_REQUIRED) {
                            restart = true;
                        }
                    }
                    final float p = (float) step / total * 0.85f;
                    Minecraft.getInstance().execute(() -> progress = p);
                }

                for (String name : diff.toDisable()) {
                    step++;
                    Path active = modsDir.resolve(name);
                    Path disabled = modsDir.resolve(name + ".disabled");
                    if (Files.isRegularFile(active)) {
                        Files.move(active, disabled, StandardCopyOption.REPLACE_EXISTING);
                        restart = true;
                    }
                    final float p = (float) step / total * 0.85f;
                    Minecraft.getInstance().execute(() -> progress = p);
                }

                final boolean finalRestart = restart;
                Minecraft.getInstance().execute(() -> {
                    progress = 0.92f;
                    currentMod = "Ресурсы и данные";
                    status = "Перезагрузка ресурсов...";
                    // Always reload resources immediately so updated assets/lang/models take effect right away!
                    Minecraft.getInstance().reloadResourcePacks().thenRun(() ->
                            Minecraft.getInstance().execute(() -> {
                                syncing = false;
                                done = true;
                                needsRestart = finalRestart;
                                progress = 1.0f;
                                currentMod = "";
                                status = finalRestart
                                        ? "§eМоды скачаны и ресурсы обновлены. Перезапустите игру для применения классов."
                                        : "§aГотово! Моды и ресурсы обновлены — можно продолжать игру.";
                                rebuildWidgets();
                            }));
                });
            } catch (Exception e) {
                Minecraft.getInstance().execute(() -> {
                    syncing = false;
                    failed = true;
                    currentMod = "";
                    status = "§cОшибка загрузки: " + e.getMessage();
                    rebuildWidgets();
                });
            }
        });
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        // Dark full-screen backdrop so player clearly sees gameplay is locked until synced
        g.fill(0, 0, this.width, this.height, 0xD0101520);
        super.render(g, mouseX, mouseY, partialTick);

        int cx = this.width / 2;
        g.drawCenteredString(this.font, this.title, cx, 26, 0xFFFFFF);
        g.drawCenteredString(this.font,
                "Скачать/обновить: " + diff.toDownload().size()
                        + "  |  Включить: " + diff.toEnable().size()
                        + "  |  Выключить: " + diff.toDisable().size(),
                cx, 44, 0xFFE599);

        // Mod list preview
        int y = 64;
        int shown = 0;
        for (KarmaModManifest.ModEntry e : diff.toDownload()) {
            if (shown++ >= 6) break;
            g.drawCenteredString(this.font, "↓ " + e.name() + " " + e.version(), cx, y, 0xA8E6CF);
            y += 12;
        }
        for (KarmaModManifest.ModEntry e : diff.toEnable()) {
            if (shown++ >= 6) break;
            g.drawCenteredString(this.font, "+ " + e.fileName(), cx, y, 0xB3E5FC);
            y += 12;
        }
        for (String name : diff.toDisable()) {
            if (shown++ >= 6) break;
            g.drawCenteredString(this.font, "- " + name + " (выкл)", cx, y, 0xFFCCBC);
            y += 12;
        }

        // Graphical progress bar
        int barW = Math.min(320, this.width - 60);
        int barH = 14;
        int barX = cx - barW / 2;
        int barY = this.height - 96;

        // Animated loading fox right above the progress bar (same random sheets as earlydisplay!)
        if (foxTextureId != null) {
            int frame = (int) ((System.currentTimeMillis() / 70L) % FOX_FRAMES);
            int frameH = foxTexH / FOX_FRAMES;
            int drawW = 128;
            int drawH = 64;
            g.blit(foxTextureId, cx - drawW / 2, barY - drawH - 18, drawW, drawH,
                    0, frame * frameH, foxTexW, frameH, foxTexW, foxTexH);
        }
        g.fill(barX - 1, barY - 1, barX + barW + 1, barY + barH + 1, 0xFF556070);
        g.fill(barX, barY, barX + barW, barY + barH, 0xFF1A2230);
        int fillW = Math.max(0, Math.min(barW, Math.round(barW * progress)));
        int fillColor = failed ? 0xFFE55353 : (done ? 0xFF4CAF50 : 0xFF42A5F5);
        g.fill(barX, barY, barX + fillW, barY + barH, fillColor);
        String pct = Math.round(progress * 100f) + "%";
        g.drawCenteredString(this.font, pct, cx, barY + 3, 0xFFFFFF);

        if (!currentMod.isEmpty()) {
            g.drawCenteredString(this.font, currentMod, cx, barY - 14, 0xB3E5FC);
        }
        g.drawCenteredString(this.font, status, cx, barY + barH + 8, 0xFFFFFF);
    }

    @Override
    public boolean shouldCloseOnEsc() {
        // Player cannot dismiss or bypass the mandatory update screen until done.
        return done && !needsRestart;
    }

    @Override
    public boolean isPauseScreen() {
        return true;
    }
}
