package net.neoforged.neoforge.internal;

import com.mojang.brigadier.CommandDispatcher;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.network.payload.KarmaModActionPayload;
import net.neoforged.neoforge.network.payload.KarmaModSyncPayload;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Server-authoritative manager for Karma modpack manifest, permissions, Modrinth installs, and player sync.
 */
public final class KarmaModManager {
    private static final Logger LOGGER = LoggerFactory.getLogger(KarmaModManager.class);
    private static final int ADMIN_PERMISSION_LEVEL = 4;
    private static final Object MANIFEST_LOCK = new Object();
    private static final ExecutorService ACTION_EXECUTOR = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(16),
            r -> {
                Thread t = new Thread(r, "karma-mod-manager");
                t.setDaemon(true);
                return t;
            },
            (r, ex) -> LOGGER.warn("KarmaModManager queue full; dropping duplicate action")
    );

    private KarmaModManager() {}

    public static boolean isAdmin(ServerPlayer player) {
        if (player == null) return false;
        MinecraftServer server = player.server;
        // Singleplayer host or OP level 4
        if (server != null && server.isSingleplayerOwner(player.getGameProfile())) {
            return true;
        }
        return player.hasPermissions(ADMIN_PERMISSION_LEVEL);
    }

    public static Path serverDir(MinecraftServer server) {
        return server.getServerDirectory();
    }

    public static KarmaModManifest loadCurrent(MinecraftServer server) {
        synchronized (MANIFEST_LOCK) {
            Path dir = serverDir(server);
            KarmaModManifest manifest = KarmaModManifest.load(dir);
            manifest.syncFromDisk(dir.resolve("mods"));
            return manifest;
        }
    }

    public static void sendSync(ServerPlayer player, boolean openPanel, String message) {
        MinecraftServer server = player.server;
        if (server == null) return;
        KarmaModManifest manifest = loadCurrent(server);
        PacketDistributor.sendToPlayer(player, new KarmaModSyncPayload(
                manifest.toJson(),
                isAdmin(player),
                openPanel,
                message == null ? "" : message
        ));
    }

    public static void broadcastSync(MinecraftServer server, String message) {
        broadcastSync(server, message, null);
    }

    private static void broadcastSync(MinecraftServer server, String message, ServerPlayer openFor) {
        KarmaModManifest manifest = loadCurrent(server);
        String json = manifest.toJson();
        String msg = message == null ? "" : message;
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            PacketDistributor.sendToPlayer(p, new KarmaModSyncPayload(
                    json,
                    isAdmin(p),
                    openFor != null && p.getUUID().equals(openFor.getUUID()),
                    msg
            ));
        }
    }

    public static void registerCommands(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("karma")
                .then(Commands.literal("mods").executes(ctx -> {
                    ServerPlayer player = ctx.getSource().getPlayerOrException();
                    sendSync(player, true, isAdmin(player)
                            ? "Режим администратора"
                            : "Только просмотр (нужны права OP 4)");
                    return 1;
                }))
                .then(Commands.literal("sync").executes(ctx -> {
                    ServerPlayer player = ctx.getSource().getPlayerOrException();
                    sendSync(player, false, "Проверка синхронизации модов...");
                    ctx.getSource().sendSuccess(() -> Component.literal("Манифест модов отправлен."), false);
                    return 1;
                }))
                .then(Commands.literal("reload").requires(src -> src.hasPermission(ADMIN_PERMISSION_LEVEL)).executes(ctx -> {
                    MinecraftServer server = ctx.getSource().getServer();
                    server.reloadResources(server.getPackRepository().getSelectedIds()).thenRun(() ->
                            ctx.getSource().sendSuccess(() -> Component.literal("Ресурсы/датапаки перезагружены без рестарта. " + KarmaHotReload.statusSummary()), true));
                    return 1;
                }))
                .then(Commands.literal("leaks").requires(src -> src.hasPermission(ADMIN_PERMISSION_LEVEL)).executes(ctx -> {
                    var leaks = KarmaHotReload.checkWorldLeaks();
                    if (leaks.isEmpty()) {
                        ctx.getSource().sendSuccess(() -> Component.literal("Утечек Level в отслеживаемых классах не найдено. " + KarmaHotReload.statusSummary()), false);
                    } else {
                        for (var leak : leaks) {
                            ctx.getSource().sendSuccess(() -> Component.literal("Утечка: " + leak.className() + "." + leak.fieldName() + " (" + leak.targetType() + ")"), false);
                        }
                    }
                    return 1;
                })));
    }

    public static void handleAction(KarmaModActionPayload payload, IPayloadContext context) {
        if (!(context.player() instanceof ServerPlayer player)) return;
        MinecraftServer server = player.server;
        if (server == null) return;
        if (!KarmaBetaConfig.isBetaEnabled()) {
            sendSync(player, true, "Бета-функции (хотсвап модов) выключены в karma-experimental.properties");
            return;
        }

        int action = payload.action();
        if (action == KarmaModActionPayload.ACTION_OPEN_PANEL || action == KarmaModActionPayload.ACTION_REFRESH) {
            sendSync(player, action == KarmaModActionPayload.ACTION_OPEN_PANEL, "Список обновлён");
            return;
        }

        // Strict server-side authorization for ALL mutating actions
        if (!isAdmin(player)) {
            sendSync(player, true, "Нет прав администратора (нужен OP 4)");
            LOGGER.warn("Rejected Karma mod action {} from non-admin {}", action, player.getName().getString());
            return;
        }

        Path dir = serverDir(server);
        Path modsDir = dir.resolve("mods");

        CompletableFuture.runAsync(() -> {
            try {
                KarmaModManifest manifest = KarmaModManifest.load(dir);
                manifest.syncFromDisk(modsDir);
                String status;
                switch (action) {
                    case KarmaModActionPayload.ACTION_INSTALL_MODRINTH -> {
                        String projectId = payload.arg1();
                        String title = payload.arg2();
                        KarmaModManifest.ModEntry entry = KarmaModrinthClient.resolveLatest(projectId, title, true);
                        KarmaModrinthClient.downloadVerified(entry, modsDir);
                        manifest.upsert(entry);
                        manifest.save(dir);
                        Path jarPath = modsDir.resolve(entry.fileName());
                        var kind = KarmaHotReload.classifyJar(jarPath);
                        boolean liveOk = kind != KarmaHotReload.ReloadKind.RESTART_REQUIRED && KarmaHotReload.loadModJarLive(jarPath);
                        if (kind == KarmaHotReload.ReloadKind.RESOURCES_ONLY || liveOk) {
                            server.execute(() -> server.reloadResources(server.getPackRepository().getSelectedIds()));
                        }
                        status = "Установлен: " + entry.name() + " (" + entry.version() + "). "
                                + (liveOk ? "Загружен на лету без рестарта." : kind.label);
                    }
                    case KarmaModActionPayload.ACTION_UPDATE_MOD -> {
                        String fileName = payload.arg1();
                        KarmaModManifest.ModEntry existing = manifest.findByFile(fileName);
                        if (existing == null || existing.projectId() == null || existing.projectId().isBlank()) {
                            status = "Нет Modrinth ID для обновления: " + fileName;
                        } else {
                            KarmaModManifest.ModEntry latest = KarmaModrinthClient.resolveLatest(
                                    existing.projectId(), existing.name(), existing.clientRequired());
                            if (latest.sha512().equalsIgnoreCase(existing.sha512())) {
                                status = "Уже актуальная версия: " + existing.name();
                            } else {
                                KarmaModrinthClient.downloadVerified(latest, modsDir);
                                if (!existing.fileName().equalsIgnoreCase(latest.fileName())) {
                                    backupAndDelete(modsDir, existing.fileName());
                                }
                                manifest.upsert(latest);
                                manifest.save(dir);
                                Path latestJar = modsDir.resolve(latest.fileName());
                                var kind = KarmaHotReload.classifyJar(latestJar);
                                boolean liveOk = kind != KarmaHotReload.ReloadKind.RESTART_REQUIRED && KarmaHotReload.loadModJarLive(latestJar);
                                if (kind == KarmaHotReload.ReloadKind.RESOURCES_ONLY || liveOk) {
                                    server.execute(() -> server.reloadResources(server.getPackRepository().getSelectedIds()));
                                }
                                status = "Обновлён: " + latest.name() + " -> " + latest.version() + ". "
                                        + (liveOk ? "Обновлён на лету без рестарта." : kind.label);
                            }
                        }
                    }
                    case KarmaModActionPayload.ACTION_TOGGLE_MOD -> {
                        String fileName = payload.arg1();
                        if (!KarmaModManifest.isSafeJarName(fileName)) {
                            status = "Недопустимое имя файла";
                            break;
                        }
                        Path active = modsDir.resolve(fileName);
                        Path disabled = modsDir.resolve(fileName + ".disabled");
                        if (Files.isRegularFile(active)) {
                            KarmaHotReload.unloadModLive(fileName);
                            Files.move(active, disabled, StandardCopyOption.REPLACE_EXISTING);
                            status = "Выключен: " + fileName + " (live-загрузчик закрыт)";
                        } else if (Files.isRegularFile(disabled)) {
                            Files.move(disabled, active, StandardCopyOption.REPLACE_EXISTING);
                            boolean liveOk = KarmaHotReload.loadModJarLive(active);
                            status = "Включён: " + fileName + (liveOk ? " (загружен на лету)" : " (нужен перезапуск)");
                        } else {
                            status = "Файл не найден: " + fileName;
                        }
                        manifest.syncFromDisk(modsDir);
                        manifest.save(dir);
                    }
                    case KarmaModActionPayload.ACTION_REMOVE_MOD -> {
                        String fileName = payload.arg1();
                        if (!KarmaModManifest.isSafeJarName(fileName)) {
                            status = "Недопустимое имя файла";
                            break;
                        }
                        KarmaHotReload.unloadModLive(fileName);
                        backupAndDelete(modsDir, fileName);
                        manifest.removeByFile(fileName);
                        manifest.save(dir);
                        status = "Удалён в бэкап: " + fileName + " (нужен перезапуск)";
                    }
                    case KarmaModActionPayload.ACTION_TOGGLE_SERVER_FERRITE -> {
                        boolean next = !KarmaBetaConfig.isFerriteModeEnabled();
                        KarmaBetaConfig.setFerriteModeEnabled(next);
                        status = "Серверный Ferrite-режим: " + (next ? "ВКЛ" : "ВЫКЛ")
                                + " (сохранено в karma-experimental.properties, треб. перезагрузка сервера)";
                    }
                    default -> status = "Неизвестное действие";
                }
                String finalStatus = status;
                server.execute(() -> broadcastSync(server, finalStatus, player));
            } catch (Exception e) {
                LOGGER.warn("Karma mod action {} failed: {}", action, e.toString());
                String err = "Ошибка: " + e.getMessage();
                server.execute(() -> sendSync(player, true, err));
            }
        }, ACTION_EXECUTOR);
    }

    private static void backupAndDelete(Path modsDir, String fileName) throws Exception {
        Path backup = modsDir.resolve(".karma-backup");
        Files.createDirectories(backup);
        for (Path p : new Path[] { modsDir.resolve(fileName), modsDir.resolve(fileName + ".disabled") }) {
            if (Files.isRegularFile(p)) {
                Files.move(p, backup.resolve(p.getFileName()), StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }
}
