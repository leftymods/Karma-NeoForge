package net.neoforged.neoforge.client.gui;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.internal.KarmaModManifest;
import net.neoforged.neoforge.internal.KarmaModrinthClient;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.payload.KarmaModActionPayload;
import net.neoforged.neoforge.network.payload.KarmaModSyncPayload;

/**
 * In-game Karma mod manager GUI: server-authoritative admin panel + built-in Modrinth browser.
 * Non-admin players can browse the server mod list in read-only mode.
 */
public final class KarmaModAdminScreen extends Screen {
    private static final int PAGE_SIZE = 6;
    private static final int ROW_H = 26;

    private final Screen parent;
    private KarmaModManifest manifest;
    private boolean isAdmin;
    private String status;
    private boolean modrinthTab = false;
    private int page = 0;
    private String searchQuery = "";
    private List<KarmaModrinthClient.SearchHit> searchHits = new ArrayList<>();
    private EditBox searchBox;

    public KarmaModAdminScreen(Screen parent, KarmaModManifest manifest, boolean isAdmin, String status) {
        super(Component.literal("Karma — Управление модами"));
        this.parent = parent;
        this.manifest = manifest == null ? new KarmaModManifest() : manifest;
        this.isAdmin = isAdmin;
        this.status = status == null ? "" : status;
    }

    public static void handleSyncPayload(KarmaModSyncPayload payload) {
        Minecraft mc = Minecraft.getInstance();
        KarmaModManifest incoming = KarmaModManifest.fromJson(payload.manifestJson());
        if (mc.screen instanceof KarmaModAdminScreen admin) {
            admin.applyUpdate(incoming, payload.isAdmin(), payload.statusMessage());
            return;
        }
        if (payload.openPanel()) {
            mc.setScreen(new KarmaModAdminScreen(mc.screen, incoming, payload.isAdmin(), payload.statusMessage()));
            return;
        }
        // Background sync on login / live admin update: check if local client is missing anything
        KarmaModManifest.Diff diff = KarmaModManifest.computeDiff(incoming, mc.gameDirectory.toPath().resolve("mods"));
        if (!diff.isEmpty() && !mc.isLocalServer()) {
            mc.setScreen(new KarmaModSyncScreen(mc.screen, incoming, diff, payload.statusMessage()));
        }
    }

    public void applyUpdate(KarmaModManifest manifest, boolean isAdmin, String status) {
        this.manifest = manifest;
        this.isAdmin = isAdmin;
        this.status = status == null ? "" : status;
        this.rebuildWidgets();
    }

    @Override
    protected void init() {
        int cx = this.width / 2;
        int top = 36;

        Button tabInstalled = Button.builder(Component.literal("Установленные (" + manifest.mods.size() + ")"), b -> {
            modrinthTab = false;
            page = 0;
            rebuildWidgets();
        }).bounds(cx - 170, top, 166, 20).build();
        tabInstalled.active = modrinthTab;
        addRenderableWidget(tabInstalled);

        Button tabModrinth = Button.builder(Component.literal("Modrinth"), b -> {
            modrinthTab = true;
            page = 0;
            rebuildWidgets();
            if (searchHits.isEmpty()) runSearch();
        }).bounds(cx + 4, top, 166, 20).build();
        tabModrinth.active = !modrinthTab;
        addRenderableWidget(tabModrinth);

        int listTop = top + 30;
        if (modrinthTab) {
            searchBox = new EditBox(this.font, cx - 170, listTop, 256, 20, Component.literal("Поиск модов"));
            searchBox.setValue(searchQuery);
            searchBox.setHint(Component.literal("Поиск на Modrinth (NeoForge 1.21.1)..."));
            searchBox.setResponder(v -> searchQuery = v);
            addRenderableWidget(searchBox);
            addRenderableWidget(Button.builder(Component.literal("Найти"), b -> {
                page = 0;
                runSearch();
            }).bounds(cx + 92, listTop, 78, 20).build());
            listTop += 26;
        }

        int total = modrinthTab ? searchHits.size() : manifest.mods.size();
        int maxPage = Math.max(0, (total - 1) / PAGE_SIZE);
        if (page > maxPage) page = maxPage;
        int start = page * PAGE_SIZE;
        int end = Math.min(total, start + PAGE_SIZE);

        for (int i = start; i < end; i++) {
            int rowY = listTop + (i - start) * ROW_H;
            if (modrinthTab) {
                KarmaModrinthClient.SearchHit hit = searchHits.get(i);
                Button installBtn = Button.builder(Component.literal("Установить"), b -> {
                    sendAction(KarmaModActionPayload.ACTION_INSTALL_MODRINTH, hit.projectId(), hit.title());
                    status = "Установка " + hit.title() + "...";
                    rebuildWidgets();
                }).bounds(cx + 88, rowY, 82, 20).build();
                installBtn.active = isAdmin;
                addRenderableWidget(installBtn);
            } else {
                KarmaModManifest.ModEntry entry = manifest.mods.get(i);
                Button toggleBtn = Button.builder(Component.literal(entry.enabled() ? "Выкл" : "Вкл"), b -> {
                    sendAction(KarmaModActionPayload.ACTION_TOGGLE_MOD, entry.fileName(), "");
                    status = "Переключение " + entry.fileName() + "...";
                }).bounds(cx + 12, rowY, 44, 20).build();
                toggleBtn.active = isAdmin;
                addRenderableWidget(toggleBtn);

                Button updateBtn = Button.builder(Component.literal("Обн."), b -> {
                    sendAction(KarmaModActionPayload.ACTION_UPDATE_MOD, entry.fileName(), "");
                    status = "Проверка обновления " + entry.name() + "...";
                }).bounds(cx + 60, rowY, 46, 20).build();
                updateBtn.active = isAdmin && entry.projectId() != null && !entry.projectId().isBlank();
                addRenderableWidget(updateBtn);

                Button removeBtn = Button.builder(Component.literal("Удал."), b -> {
                    sendAction(KarmaModActionPayload.ACTION_REMOVE_MOD, entry.fileName(), "");
                    status = "Удаление " + entry.fileName() + "...";
                }).bounds(cx + 110, rowY, 60, 20).build();
                removeBtn.active = isAdmin;
                addRenderableWidget(removeBtn);
            }
        }

        int bottom = this.height - 32;
        Button prevBtn = Button.builder(Component.literal("←"), b -> {
            if (page > 0) {
                page--;
                rebuildWidgets();
            }
        }).bounds(cx - 170, bottom, 30, 20).build();
        prevBtn.active = page > 0;
        addRenderableWidget(prevBtn);

        Button nextBtn = Button.builder(Component.literal("→"), b -> {
            if (page < maxPage) {
                page++;
                rebuildWidgets();
            }
        }).bounds(cx - 136, bottom, 30, 20).build();
        nextBtn.active = page < maxPage;
        addRenderableWidget(nextBtn);

        Button ferriteBtn = Button.builder(Component.literal("Ferrite сервер"), b -> {
            sendAction(KarmaModActionPayload.ACTION_TOGGLE_SERVER_FERRITE, "", "");
            status = "Переключение серверного Ferrite-режима...";
            rebuildWidgets();
        }).bounds(this.width - 106, 6, 100, 20).build();
        ferriteBtn.active = isAdmin;
        addRenderableWidget(ferriteBtn);

        addRenderableWidget(Button.builder(Component.literal("Обновить список"), b ->
                sendAction(KarmaModActionPayload.ACTION_REFRESH, "", "")
        ).bounds(cx - 98, bottom, 120, 20).build());

        addRenderableWidget(Button.builder(Component.literal("Закрыть"), b -> onClose())
                .bounds(cx + 30, bottom, 140, 20).build());
    }

    private void runSearch() {
        String q = searchQuery;
        status = "Поиск на Modrinth...";
        CompletableFuture.runAsync(() -> {
            try {
                List<KarmaModrinthClient.SearchHit> hits = KarmaModrinthClient.search(q, 24);
                Minecraft.getInstance().execute(() -> {
                    this.searchHits = hits;
                    this.status = "Найдено: " + hits.size();
                    this.rebuildWidgets();
                });
            } catch (Exception e) {
                Minecraft.getInstance().execute(() -> {
                    this.status = "Ошибка Modrinth: " + e.getMessage();
                    this.rebuildWidgets();
                });
            }
        });
    }

    private static void sendAction(int action, String arg1, String arg2) {
        PacketDistributor.sendToServer(new KarmaModActionPayload(action, arg1, arg2));
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        super.render(g, mouseX, mouseY, partialTick);
        int cx = this.width / 2;
        g.drawCenteredString(this.font, this.title, cx, 12, 0xFFFFFF);
        String role = isAdmin ? "§aАдминистратор (OP)" : "§eТолько просмотр (нужен OP 4)";
        g.drawCenteredString(this.font, role, cx, 24, 0xFFFFFF);

        int listTop = 36 + 30 + (modrinthTab ? 26 : 0);
        int total = modrinthTab ? searchHits.size() : manifest.mods.size();
        int start = page * PAGE_SIZE;
        int end = Math.min(total, start + PAGE_SIZE);
        for (int i = start; i < end; i++) {
            int rowY = listTop + (i - start) * ROW_H + 5;
            if (modrinthTab) {
                KarmaModrinthClient.SearchHit hit = searchHits.get(i);
                String label = trim(hit.title(), 36);
                g.drawString(this.font, label, cx - 170, rowY, 0xFFFFFF);
                g.drawString(this.font, "↓ " + hit.downloads(), cx + 24, rowY, 0xAAAAAA);
            } else {
                KarmaModManifest.ModEntry entry = manifest.mods.get(i);
                String color = entry.enabled() ? "§f" : "§7[выкл] ";
                String label = trim(color + entry.name(), 30);
                g.drawString(this.font, label, cx - 170, rowY, 0xFFFFFF);
            }
        }
        int maxPage = Math.max(1, (total + PAGE_SIZE - 1) / PAGE_SIZE);
        g.drawCenteredString(this.font, (page + 1) + " / " + maxPage, cx, this.height - 46, 0xCCCCCC);
        if (!status.isEmpty()) {
            g.drawCenteredString(this.font, trim(status, 68), cx, this.height - 12, 0xFFE599);
        }
    }

    private String trim(String text, int maxChars) {
        if (text == null) return "";
        return text.length() <= maxChars ? text : text.substring(0, maxChars - 1) + "…";
    }

    @Override
    public void onClose() {
        this.minecraft.setScreen(parent);
    }
}
