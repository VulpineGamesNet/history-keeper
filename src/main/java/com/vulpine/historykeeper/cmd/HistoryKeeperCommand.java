package com.vulpine.historykeeper.cmd;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.vulpine.historykeeper.Config;
import com.vulpine.historykeeper.HistoryKeeper;
import com.vulpine.historykeeper.backup.RollbackService;
import com.vulpine.historykeeper.db.Database;
import com.vulpine.historykeeper.db.LogWriter;
import com.vulpine.historykeeper.inv.InventoryService;
import com.vulpine.historykeeper.inv.OfflineInventoryView;
import com.vulpine.historykeeper.log.CompletableRunner;
import com.vulpine.historykeeper.log.PlayerIndex;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** /historykeeper (aliases /hk, /hkeeper) command tree. */
public final class HistoryKeeperCommand {

    public static void register(CommandDispatcher<CommandSourceStack> d) {
        LiteralArgumentBuilder<CommandSourceStack> root = build("historykeeper");
        var registered = d.register(root);
        d.register(Commands.literal("hk").requires(s -> s.hasPermission(2)).redirect(registered));
        d.register(Commands.literal("hkeeper").requires(s -> s.hasPermission(2)).redirect(registered));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> build(String name) {
        return Commands.literal(name)
            .requires(s -> s.hasPermission(2))

            .then(Commands.literal("status").executes(c -> status(c.getSource())))
            .then(Commands.literal("pause").executes(c -> setPaused(c.getSource(), true)))
            .then(Commands.literal("resume").executes(c -> setPaused(c.getSource(), false)))
            .then(Commands.literal("reload").executes(c -> {
                Config.reload();
                reply(c.getSource(), "Configuration reloaded.", ChatFormatting.GREEN);
                return 1;
            }))
            .then(Commands.literal("purge").executes(c -> {
                if (notReady(c.getSource())) return 0;
                CompletableRunner.run(() -> HistoryKeeper.backups().purge());
                reply(c.getSource(), "Purging old records in the background.", ChatFormatting.GREEN);
                return 1;
            }))

            // ---- inspector ----
            .then(Commands.literal("inspect")
                .executes(c -> {
                    ServerPlayer sp = c.getSource().getPlayerOrException();
                    boolean on = Inspector.toggle(sp);
                    reply(c.getSource(), on
                            ? "Inspector enabled. Break or right-click a block to see its history."
                            : "Inspector disabled.", on ? ChatFormatting.GREEN : ChatFormatting.YELLOW);
                    return 1;
                })
                .then(Commands.literal("block")
                    .then(Commands.argument("pos", BlockPosArgument.blockPos())
                        .executes(c -> inspectBlock(c.getSource(), BlockPosArgument.getLoadedBlockPos(c, "pos"), 1))
                        .then(Commands.argument("page", IntegerArgumentType.integer(1))
                            .executes(c -> inspectBlock(c.getSource(), BlockPosArgument.getLoadedBlockPos(c, "pos"),
                                    IntegerArgumentType.getInteger(c, "page"))))))
                .then(Commands.literal("player")
                    .then(Commands.argument("target", StringArgumentType.word())
                        .suggests(HistoryKeeperCommand::suggestPlayers)
                        .executes(c -> {
                            Inspector.showPlayer(c.getSource().getPlayerOrException(),
                                    StringArgumentType.getString(c, "target"), 1);
                            return 1;
                        })
                        .then(Commands.argument("page", IntegerArgumentType.integer(1))
                            .executes(c -> {
                                Inspector.showPlayer(c.getSource().getPlayerOrException(),
                                        StringArgumentType.getString(c, "target"),
                                        IntegerArgumentType.getInteger(c, "page"));
                                return 1;
                            })))))

            // ---- lookups ----
            .then(Commands.literal("player")
                .then(Commands.argument("target", StringArgumentType.word())
                    .suggests(HistoryKeeperCommand::suggestPlayers)
                    .executes(c -> listBackups(c.getSource(), StringArgumentType.getString(c, "target")))))
            .then(Commands.literal("chunk").executes(c -> chunkInfo(c.getSource())))

            // ---- inventories ----
            .then(Commands.literal("inventory")
                .then(Commands.argument("target", StringArgumentType.word())
                    .suggests(HistoryKeeperCommand::suggestPlayers)
                    .executes(c -> openInv(c.getSource(), StringArgumentType.getString(c, "target"), "inventory"))))
            .then(Commands.literal("enderchest")
                .then(Commands.argument("target", StringArgumentType.word())
                    .suggests(HistoryKeeperCommand::suggestPlayers)
                    .executes(c -> openInv(c.getSource(), StringArgumentType.getString(c, "target"), "enderchest"))))

            // ---- backups ----
            .then(Commands.literal("backup")
                .then(Commands.literal("all").executes(c -> {
                    if (notReady(c.getSource())) return 0;
                    HistoryKeeper.backups().backupAllInventories();
                    HistoryKeeper.backups().backupActiveChunks();
                    reply(c.getSource(), "Backup of inventories and active chunks started.", ChatFormatting.GREEN);
                    return 1;
                }))
                .then(Commands.literal("players").executes(c -> {
                    if (notReady(c.getSource())) return 0;
                    HistoryKeeper.backups().backupAllInventories();
                    reply(c.getSource(), "Inventory backup started.", ChatFormatting.GREEN);
                    return 1;
                }))
                .then(Commands.literal("chunks").executes(c -> {
                    if (notReady(c.getSource())) return 0;
                    HistoryKeeper.backups().backupActiveChunks();
                    reply(c.getSource(), "Chunk backup started.", ChatFormatting.GREEN);
                    return 1;
                })))

            // ---- rollback ----
            .then(Commands.literal("rollback")
                .then(Commands.literal("area")
                    .then(Commands.argument("radius", IntegerArgumentType.integer(0, 128))
                        .then(Commands.argument("seconds", IntegerArgumentType.integer(1))
                            .executes(c -> rollbackArea(c.getSource(),
                                    IntegerArgumentType.getInteger(c, "radius"),
                                    IntegerArgumentType.getInteger(c, "seconds"), null))
                            .then(Commands.argument("player", StringArgumentType.word())
                                .suggests(HistoryKeeperCommand::suggestPlayers)
                                .executes(c -> rollbackArea(c.getSource(),
                                        IntegerArgumentType.getInteger(c, "radius"),
                                        IntegerArgumentType.getInteger(c, "seconds"),
                                        StringArgumentType.getString(c, "player")))))))
                .then(Commands.literal("chunk")
                    .then(Commands.argument("radius", IntegerArgumentType.integer(0, 8))
                        .then(Commands.argument("backup", IntegerArgumentType.integer(1))
                            .executes(c -> rollbackChunks(c.getSource(),
                                    IntegerArgumentType.getInteger(c, "radius"),
                                    IntegerArgumentType.getInteger(c, "backup"))))))
                .then(Commands.literal("player")
                    .then(Commands.argument("target", StringArgumentType.word())
                        .suggests(HistoryKeeperCommand::suggestPlayers)
                        .then(Commands.argument("backup", IntegerArgumentType.integer(1))
                            .executes(c -> rollbackPlayer(c.getSource(),
                                    StringArgumentType.getString(c, "target"),
                                    IntegerArgumentType.getInteger(c, "backup"), "inventory"))
                            .then(Commands.literal("enderchest")
                                .executes(c -> rollbackPlayer(c.getSource(),
                                        StringArgumentType.getString(c, "target"),
                                        IntegerArgumentType.getInteger(c, "backup"), "enderchest")))))))

            .then(Commands.literal("undo").executes(c -> {
                var src = c.getSource();
                RollbackService.undo(src.getLevel(), src.getTextName(),
                        msg -> reply(src, msg, ChatFormatting.GREEN));
                return 1;
            }));
    }

    // ---------- implementations ----------

    private static int status(CommandSourceStack src) {
        LogWriter w = HistoryKeeper.writer();
        Database db = HistoryKeeper.db();
        Runtime rt = Runtime.getRuntime();
        reply(src, "---- History Keeper ----", ChatFormatting.GOLD);
        reply(src, "Storage: " + Config.get().storageType + (db != null && db.isMysql() ? " (remote)" : " (local file)"),
                ChatFormatting.GRAY);
        String state = HistoryKeeper.isFailed() ? "FAILED (database unavailable)"
                : HistoryKeeper.isPaused() ? "PAUSED" : "running";
        reply(src, "State: " + state,
                HistoryKeeper.active() ? ChatFormatting.GREEN : ChatFormatting.RED);
        if (w != null) {
            reply(src, "Queue: " + w.queueSize() + " | written: " + w.writtenCount()
                    + " | dropped: " + w.droppedCount(), ChatFormatting.GRAY);
            reply(src, "Writer threads: " + w.threadCount() + " | last flush: " + w.lastFlushMicros() + "us",
                    ChatFormatting.GRAY);
        }
        var b = HistoryKeeper.backups();
        if (b != null) {
            reply(src, "Last inventory backup: " + (b.lastInventoryBackup() == 0 ? "never" : Inspector.ago(b.lastInventoryBackup())),
                    ChatFormatting.GRAY);
            reply(src, "Last chunk backup: " + (b.lastChunkBackup() == 0 ? "never" : Inspector.ago(b.lastChunkBackup())),
                    ChatFormatting.GRAY);
        }
        reply(src, "Memory: " + ((rt.totalMemory() - rt.freeMemory()) / 1048576) + "/" + (rt.maxMemory() / 1048576) + " MB",
                ChatFormatting.GRAY);
        return 1;
    }

    private static int setPaused(CommandSourceStack src, boolean paused) {
        if (HistoryKeeper.isFailed()) {
            reply(src, "History Keeper failed to start its database; check the server log.", ChatFormatting.RED);
            return 0;
        }
        HistoryKeeper.setPaused(paused);
        reply(src, paused ? "Logging paused." : "Logging resumed.",
                paused ? ChatFormatting.YELLOW : ChatFormatting.GREEN);
        return 1;
    }

    private static int inspectBlock(CommandSourceStack src, BlockPos pos, int page) {
        try {
            Inspector.showBlock(src.getPlayerOrException(), src.getLevel(), pos, page);
        } catch (Exception e) {
            reply(src, "This command must be run by a player.", ChatFormatting.RED);
        }
        return 1;
    }

    private static int openInv(CommandSourceStack src, String target, String kind) {
        try {
            ServerPlayer viewer = src.getPlayerOrException();
            // resolve() may hit the database, which must never block the server thread
            resolveAsync(src, target, id -> {
                if (!OfflineInventoryView.open(viewer, id, target, kind)) {
                    reply(src, "No " + kind + " data found for " + target + ".", ChatFormatting.RED);
                    return;
                }
                LogWriter.log("admin", viewer.getGameProfile().getName(), viewer.getUUID().toString(), null,
                        0, 0, 0, target, "opened " + kind);
            });
            return 1;
        } catch (Exception e) {
            reply(src, "This command must be run by a player.", ChatFormatting.RED);
            return 0;
        }
    }

    private static int listBackups(CommandSourceStack src, String target) {
        CompletableRunner.run(() -> {
            Optional<UUID> resolved = PlayerIndex.resolve(target);
            var srv = HistoryKeeper.server();
            if (srv == null) return;
            if (resolved.isEmpty()) {
                srv.execute(() -> reply(src, "Unknown player: " + target, ChatFormatting.RED));
                return;
            }
            List<InventoryService.BackupInfo> inv = InventoryService.list(resolved.get(), "inventory", 10);
            var server = HistoryKeeper.server();
            if (server == null) return;
            server.execute(() -> {
                reply(src, "---- Backups for " + target + " ----", ChatFormatting.GOLD);
                if (inv.isEmpty()) { reply(src, "No backups stored yet.", ChatFormatting.GRAY); return; }
                int i = 1;
                for (var b : inv) {
                    reply(src, "#" + (i++) + " " + Inspector.time(b.ts()) + " (" + Inspector.ago(b.ts()) + ") "
                            + (b.reason() == null ? "" : b.reason()), ChatFormatting.GRAY);
                }
                reply(src, "Restore with /hk rollback player " + target + " <number>", ChatFormatting.YELLOW);
            });
        });
        return 1;
    }

    /** Resolves a player name off-thread, then runs the action back on the server thread. */
    private static void resolveAsync(CommandSourceStack src, String target, java.util.function.Consumer<UUID> action) {
        CompletableRunner.run(() -> {
            Optional<UUID> id = PlayerIndex.resolve(target);
            var server = HistoryKeeper.server();
            if (server == null) return;
            server.execute(() -> {
                if (id.isEmpty()) {
                    reply(src, "Unknown player: " + target, ChatFormatting.RED);
                    return;
                }
                action.accept(id.get());
            });
        });
    }

    private static int chunkInfo(CommandSourceStack src) {
        try {
            ServerPlayer sp = src.getPlayerOrException();
            ServerLevel level = src.getLevel();
            int cx = sp.chunkPosition().x, cz = sp.chunkPosition().z;
            Database db = HistoryKeeper.db();
            if (db == null) { reply(src, "Database is not available.", ChatFormatting.RED); return 0; }
            String dim = level.dimension().location().toString();
            CompletableRunner.run(() -> {
                List<String> lines = db.withQuiet(c -> {
                    List<String> out = new java.util.ArrayList<>();
                    try (PreparedStatement ps = c.prepareStatement("SELECT ts,reason FROM " + db.t("chunk_backups") +
                            " WHERE dimension=? AND chunk_x=? AND chunk_z=? ORDER BY ts DESC LIMIT 5")) {
                        ps.setString(1, dim); ps.setInt(2, cx); ps.setInt(3, cz);
                        try (ResultSet rs = ps.executeQuery()) {
                            int i = 1;
                            while (rs.next()) out.add("#" + (i++) + " " + Inspector.time(rs.getLong(1))
                                    + " (" + rs.getString(2) + ")");
                        }
                    }
                    try (PreparedStatement ps = c.prepareStatement("SELECT DISTINCT actor FROM " + db.t("blocks") +
                            " WHERE dimension=? AND chunk_x=? AND chunk_z=? ORDER BY ts DESC LIMIT 8")) {
                        ps.setString(1, dim); ps.setInt(2, cx); ps.setInt(3, cz);
                        try (ResultSet rs = ps.executeQuery()) {
                            StringBuilder sb = new StringBuilder("Recent builders: ");
                            boolean any = false;
                            while (rs.next()) { sb.append(rs.getString(1)).append(" "); any = true; }
                            if (any) out.add(sb.toString());
                        }
                    }
                    return out;
                }, List.of());
                var server = HistoryKeeper.server();
                if (server == null) return;
                server.execute(() -> {
                    reply(src, "---- Chunk " + cx + ", " + cz + " (" + dim + ") ----", ChatFormatting.GOLD);
                    if (lines.isEmpty()) reply(src, "No chunk backups stored.", ChatFormatting.GRAY);
                    else lines.forEach(l -> reply(src, l, ChatFormatting.GRAY));
                });
            });
            return 1;
        } catch (Exception e) {
            reply(src, "This command must be run by a player.", ChatFormatting.RED);
            return 0;
        }
    }

    private static int rollbackArea(CommandSourceStack src, int radius, int seconds, String player) {
        try {
            BlockPos center = src.getPlayerOrException().blockPosition();
            RollbackService.rollbackArea(src.getLevel(), center, radius, seconds, player, src.getTextName(),
                    msg -> reply(src, msg, ChatFormatting.GREEN));
            return 1;
        } catch (Exception e) {
            reply(src, "This command must be run by a player.", ChatFormatting.RED);
            return 0;
        }
    }

    private static int rollbackChunks(CommandSourceStack src, int radius, int backup) {
        try {
            ServerPlayer sp = src.getPlayerOrException();
            ServerLevel level = src.getLevel();
            int cx = sp.chunkPosition().x, cz = sp.chunkPosition().z;
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    RollbackService.restoreChunk(level, cx + dx, cz + dz, backup, src.getTextName(),
                            msg -> reply(src, msg, ChatFormatting.GREEN));
                }
            }
            return 1;
        } catch (Exception e) {
            reply(src, "This command must be run by a player.", ChatFormatting.RED);
            return 0;
        }
    }

    private static int rollbackPlayer(CommandSourceStack src, String target, int backup, String kind) {
        var server = HistoryKeeper.server();
        ServerPlayer sp = server == null ? null : server.getPlayerList().getPlayerByName(target);
        if (sp == null) {
            reply(src, target + " must be online to restore their " + kind + ".", ChatFormatting.RED);
            return 0;
        }
        boolean ok = InventoryService.restore(sp, kind, backup);
        reply(src, ok ? ("Restored " + kind + " backup #" + backup + " for " + target + ".")
                      : ("No " + kind + " backup #" + backup + " for " + target + "."),
                ok ? ChatFormatting.GREEN : ChatFormatting.RED);
        return ok ? 1 : 0;
    }

    // ---------- helpers ----------

    private static java.util.concurrent.CompletableFuture<com.mojang.brigadier.suggestion.Suggestions> suggestPlayers(
            com.mojang.brigadier.context.CommandContext<CommandSourceStack> ctx,
            com.mojang.brigadier.suggestion.SuggestionsBuilder builder) {
        var server = HistoryKeeper.server();
        if (server != null) {
            for (String n : server.getPlayerList().getPlayerNamesArray()) builder.suggest(n);
        }
        // These commands mostly target offline players, so offer previously seen
        // names from the cache too (populated asynchronously, never blocking here).
        for (String n : PlayerIndex.knownNames()) builder.suggest(n);
        return builder.buildFuture();
    }

    /** Guards commands that need a live database; reports why when it is missing. */
    private static boolean notReady(CommandSourceStack src) {
        if (HistoryKeeper.backups() != null && HistoryKeeper.db() != null) return false;
        reply(src, HistoryKeeper.isFailed()
                ? "History Keeper failed to start its database; check the server log."
                : "History Keeper is not ready yet.", ChatFormatting.RED);
        return true;
    }

    private static void reply(CommandSourceStack src, String msg, ChatFormatting color) {
        src.sendSuccess(() -> Component.literal(msg).withStyle(color), false);
    }

    private HistoryKeeperCommand() { }
}
