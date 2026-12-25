package com.vulpine.historykeeper.cmd;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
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
import net.minecraft.commands.arguments.DimensionArgument;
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

    private static final String[] HELP_TOPICS =
            {"inspect", "rollback", "backup", "inventory", "admin"};

    private static final java.util.Set<String> ROOTS = java.util.Set.of("historykeeper", "hk", "hkeeper");

    // ponytail: reflection on a private vanilla field, named as in 1.21.1. 1.21.2 replaced it with a
    // TickThrottler; on such a version this logs once and the refund is off. Access transformer if
    // it ever needs to be checked at compile time.
    private static final java.lang.reflect.Field CHAT_SPAM = chatSpamField();

    private static java.lang.reflect.Field chatSpamField() {
        try {
            var f = net.minecraft.server.network.ServerGamePacketListenerImpl.class.getDeclaredField("chatSpamTickCount");
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException | RuntimeException e) {
            HistoryKeeper.LOGGER.warn("[HistoryKeeper] chat spam counter not reachable ({}); rapid clicks on "
                    + "[Next] can get a non-op kicked for spamming", e.toString());
            return null;
        }
    }

    /**
     * Pagination, export and help are chat buttons, so every click is a chat command, and vanilla
     * adds 20 to the sender's spam counter for each (kick above 200, ops exempt, decays by 1 per
     * *tick*, so slower on a lagging server). A moderator paging through a history was "Kicked for
     * spamming" after about ten clicks. Hand the 20 back for our own commands, before vanilla adds
     * it. The root node only parses for a source that passed its permission check, so a player
     * without access gets no refund, and flooring at 0 means no credit can be banked.
     * Called from CommandEvent, which fires inside the chat-command handler, before the spam check.
     */
    public static void refundSpam(com.mojang.brigadier.ParseResults<CommandSourceStack> parse) {
        if (CHAT_SPAM == null) return;
        var nodes = parse.getContext().getNodes();
        if (nodes.isEmpty() || !ROOTS.contains(nodes.get(0).getNode().getName())) return;
        ServerPlayer sp = parse.getContext().getSource().getPlayer();
        if (sp == null) return;
        try {
            CHAT_SPAM.setInt(sp.connection, Math.max(0, CHAT_SPAM.getInt(sp.connection) - 20));
        } catch (IllegalAccessException ignored) { }
    }

    public static void register(CommandDispatcher<CommandSourceStack> d) {
        LiteralArgumentBuilder<CommandSourceStack> root = build("historykeeper");
        var registered = d.register(root);
        d.register(Commands.literal("hk").requires(s -> s.hasPermission(2)).redirect(registered));
        d.register(Commands.literal("hkeeper").requires(s -> s.hasPermission(2)).redirect(registered));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> build(String name) {
        return Commands.literal(name)
            .requires(s -> s.hasPermission(2))
            .executes(c -> help(c.getSource(), null))

            .then(Commands.literal("help")
                .executes(c -> help(c.getSource(), null))
                .then(Commands.argument("topic", StringArgumentType.word())
                    .suggests((ctx, b) -> {
                        for (String t : HELP_TOPICS) b.suggest(t);
                        return b.buildFuture();
                    })
                    .executes(c -> help(c.getSource(), StringArgumentType.getString(c, "topic")))))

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
                    return purge(c.getSource(), Config.get().purgeDays);
                })
                .then(Commands.argument("days", IntegerArgumentType.integer(1))
                    .executes(c -> {
                        if (notReady(c.getSource())) return 0;
                        return purge(c.getSource(), IntegerArgumentType.getInteger(c, "days"));
                    })))

            .then(Commands.literal("vacuum").executes(c -> {
                if (notReady(c.getSource())) return 0;
                var src = c.getSource();
                reply(src, "Compacting the database, this can take a while on a large file...",
                        ChatFormatting.YELLOW);
                CompletableRunner.run(() -> {
                    long before = HistoryKeeper.db().sizeOnDisk();
                    boolean ok = HistoryKeeper.db().vacuum();
                    long after = HistoryKeeper.db().sizeOnDisk();
                    onServerThread(() -> {
                        if (!ok) {
                            reply(src, "Compaction failed; see the server log.", ChatFormatting.RED);
                        } else if (before > 0 && after > 0) {
                            reply(src, "Compaction finished: " + humanBytes(before) + " -> " + humanBytes(after)
                                    + " (" + humanBytes(Math.max(0, before - after)) + " freed).", ChatFormatting.GREEN);
                        } else {
                            reply(src, "Compaction finished.", ChatFormatting.GREEN);
                        }
                    });
                });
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
                        .then(Commands.literal("export").executes(c -> {
                            Inspector.exportBlock(c.getSource(), c.getSource().getLevel(),
                                    BlockPosArgument.getLoadedBlockPos(c, "pos"));
                            return 1;
                        }))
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
                        .then(Commands.literal("export").executes(c -> {
                            Inspector.exportPlayer(c.getSource(), StringArgumentType.getString(c, "target"));
                            return 1;
                        }))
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
            .then(Commands.literal("curios")
                .then(Commands.argument("target", StringArgumentType.word())
                    .suggests(HistoryKeeperCommand::suggestPlayers)
                    .executes(c -> openCurios(c.getSource(), StringArgumentType.getString(c, "target")))))

            // ---- backups ----
            .then(Commands.literal("backup")
                .then(Commands.literal("all").executes(c -> {
                    if (notReady(c.getSource())) return 0;
                    reply(c.getSource(), "Backup of inventories and active chunks started...", ChatFormatting.YELLOW);
                    backupInventories(c.getSource());
                    backupChunks(c.getSource());
                    return 1;
                }))
                .then(Commands.literal("players").executes(c -> {
                    if (notReady(c.getSource())) return 0;
                    reply(c.getSource(), "Inventory backup started...", ChatFormatting.YELLOW);
                    backupInventories(c.getSource());
                    return 1;
                }))
                .then(Commands.literal("chunks").executes(c -> {
                    if (notReady(c.getSource())) return 0;
                    reply(c.getSource(), "Chunk backup started...", ChatFormatting.YELLOW);
                    backupChunks(c.getSource());
                    return 1;
                })))

            // ---- rollback ----
            .then(Commands.literal("rollback")
                .then(Commands.literal("area")
                    .then(Commands.argument("radius", IntegerArgumentType.integer(0, 128))
                        .then(at(Commands.argument("seconds", IntegerArgumentType.integer(1))
                            .executes(c -> rollbackArea(c, false, false)), false)
                            .then(at(Commands.argument("player", StringArgumentType.word())
                                .suggests(HistoryKeeperCommand::suggestPlayers)
                                .executes(c -> rollbackArea(c, true, false)), true)))))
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
                RollbackService.undo(src.getLevel(),
                        msg -> reply(src, msg, ChatFormatting.GREEN));
                return 1;
            }));
    }

    // ---------- implementations ----------

    /** One help entry: the usage line, what it does, and an optional note. */
    private record Help(String usage, String what, String note) { }

    private static java.util.List<Help> helpFor(String topic) {
        return switch (topic) {
            case "inspect" -> java.util.List.of(
                new Help("/hk inspect", "Toggle inspector mode.",
                        "While on, breaking or right-clicking a block shows its history instead of using it."),
                new Help("/hk inspect block <x> <y> <z> [page]", "History of one block: who broke, placed, or opened it.",
                        "Click the [Next] and [Prev] buttons in chat to page through."),
                new Help("/hk inspect player <name> [page]", "Everything a player did, newest first.", null),
                new Help("/hk inspect block|player ... export", "Save that history as a CSV file on the server.",
                        "Same as the [Export] button. Small exports can also be copied to your clipboard."),
                new Help("/hk chunk", "Backups and recent builders for the chunk you are standing in.", null),
                new Help("/hk player <name>", "List that player's stored inventory backups.",
                        "The numbers shown are what you pass to /hk rollback player."));
            case "rollback" -> java.util.List.of(
                new Help("/hk rollback area <radius> <seconds> [player] [at <x> <z> [dimension]]", "Undo logged block changes around you.",
                        "radius is in blocks, seconds is how far back in time. Add a name to only undo that player, "
                        + "with the lava, fire and mobs they set loose. Blocks others changed since stay as they are."),
                new Help("/hk rollback chunk <radius> <backup>", "Restore whole chunks from a snapshot.",
                        "radius 0 = just your chunk, 1 = the 3x3 around you. backup 1 = most recent."),
                new Help("/hk rollback player <name> <backup> [enderchest]", "Restore a player's inventory snapshot.",
                        "The player must be online. Their current items are snapshotted first."),
                new Help("/hk undo", "Revert the last rollback.", null));
            case "backup" -> java.util.List.of(
                new Help("/hk backup all", "Back up online players' inventories and their active chunks now.", null),
                new Help("/hk backup players", "Back up online players' inventories only.", null),
                new Help("/hk backup chunks", "Snapshot the chunks around online players.",
                        "Chunk snapshots are large; automatic ones are off by default."),
                new Help("/hk purge [days]", "Delete every record older than the given number of days.",
                        "Without a number it uses purge_days from the config (default 30). "
                        + "Runs in slices so it will not freeze a large database."),
                new Help("/hk vacuum", "Give space freed by a purge back to the disk.",
                        "SQLite never shrinks its file on its own. Run this after a big purge."));
            case "inventory" -> java.util.List.of(
                new Help("/hk inventory <name>", "Open a player's inventory, online or offline.",
                        "You can edit it; changes are saved when you close the screen."),
                new Help("/hk enderchest <name>", "Open a player's ender chest, online or offline.", null),
                new Help("/hk curios <name>", "Look at a player's Curios slots, online or offline.",
                        "Read-only. Chat lists which slot holds what. Needs the Curios mod on the server."));
            case "admin" -> java.util.List.of(
                new Help("/hk status", "Show queue size, rows written, backups, and memory use.", null),
                new Help("/hk pause", "Stop recording new events.", "Lookups and rollbacks keep working."),
                new Help("/hk resume", "Start recording again.", null),
                new Help("/hk reload", "Reload config/historykeeper.toml without restarting.", null));
            default -> java.util.List.of();
        };
    }

    private static int help(CommandSourceStack src, String topic) {
        if (topic == null) {
            reply(src, "---- History Keeper ----", ChatFormatting.GOLD);
            reply(src, "Records what happens on the server so you can look it up and undo it.",
                    ChatFormatting.GRAY);
            src.sendSuccess(() -> Component.literal("Topics: ").withStyle(ChatFormatting.GRAY)
                    .append(topicButtons()), false);
            reply(src, "Aliases: /historykeeper, /hk, /hkeeper", ChatFormatting.DARK_GRAY);
            return 1;
        }
        String key = topic.toLowerCase(java.util.Locale.ROOT);
        var entries = helpFor(key);
        if (entries.isEmpty()) {
            reply(src, "No help topic called '" + topic + "'.", ChatFormatting.RED);
            src.sendSuccess(() -> Component.literal("Topics: ").withStyle(ChatFormatting.GRAY)
                    .append(topicButtons()), false);
            return 0;
        }
        reply(src, "---- History Keeper: " + key + " ----", ChatFormatting.GOLD);
        for (Help h : entries) {
            src.sendSuccess(() -> Component.literal(h.usage()).withStyle(ChatFormatting.YELLOW), false);
            reply(src, "  " + h.what(), ChatFormatting.WHITE);
            if (h.note() != null) reply(src, "  " + h.note(), ChatFormatting.GRAY);
        }
        return 1;
    }

    /** Clickable list of the help topics. */
    private static Component topicButtons() {
        net.minecraft.network.chat.MutableComponent out = Component.literal("");
        for (int i = 0; i < HELP_TOPICS.length; i++) {
            String t = HELP_TOPICS[i];
            if (i > 0) out.append(Component.literal(" "));
            out.append(Component.literal("[" + t + "]").withStyle(net.minecraft.network.chat.Style.EMPTY
                    .withColor(ChatFormatting.GREEN)
                    .withClickEvent(new net.minecraft.network.chat.ClickEvent(
                            net.minecraft.network.chat.ClickEvent.Action.RUN_COMMAND, "/hk help " + t))
                    .withHoverEvent(new net.minecraft.network.chat.HoverEvent(
                            net.minecraft.network.chat.HoverEvent.Action.SHOW_TEXT,
                            Component.literal("/hk help " + t)))));
        }
        return out;
    }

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
                    + " | dropped: " + w.droppedCount() + " | filtered: " + w.filteredCount(),
                    ChatFormatting.GRAY);
            reply(src, "Writer threads: " + w.threadCount() + " | last flush: " + w.lastFlushMicros() + "us",
                    ChatFormatting.GRAY);
            int blacklisted = Config.get().actorBlacklist.size();
            if (blacklisted > 0) {
                reply(src, "Actor blacklist: " + blacklisted + " entr" + (blacklisted == 1 ? "y" : "ies")
                        + " (" + String.join(", ", Config.get().actorBlacklist) + ")", ChatFormatting.GRAY);
            }
            int dimBl = Config.get().dimensionBlacklist.size();
            if (dimBl > 0) {
                reply(src, "Dimension blacklist: " + dimBl + " entr" + (dimBl == 1 ? "y" : "ies")
                        + " (" + String.join(", ", Config.get().dimensionBlacklist) + ")", ChatFormatting.GRAY);
            }
            var breaks = Config.get().dimensionBreakBlacklist;
            if (!breaks.isEmpty()) reply(src, "Machine and explosion breaks not recorded in: " + String.join(", ", breaks), ChatFormatting.GRAY);
            String migration = com.vulpine.historykeeper.db.SchemaMigrator.status();
            if (migration != null) reply(src, migration, ChatFormatting.YELLOW);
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

    private static int openCurios(CommandSourceStack src, String target) {
        try {
            ServerPlayer viewer = src.getPlayerOrException();
            resolveAsync(src, target, id -> {
                List<String> lines = OfflineInventoryView.openCurios(viewer, id, target);
                if (lines == null) {
                    reply(src, "No Curios slots found for " + target
                            + " (Curios is not installed, or nothing is saved for them).", ChatFormatting.RED);
                    return;
                }
                reply(src, "---- Curios of " + target + " ----", ChatFormatting.GOLD);
                if (lines.isEmpty()) reply(src, "All slots are empty.", ChatFormatting.GRAY);
                for (String line : lines) reply(src, line, ChatFormatting.GRAY);
                LogWriter.log("admin", viewer.getGameProfile().getName(), viewer.getUUID().toString(), null,
                        0, 0, 0, target, "opened curios");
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
                    try (PreparedStatement ps = c.prepareStatement("SELECT a.name FROM " + db.t("blocks") + " b" +
                            " JOIN " + db.t("actors") + " a ON a.id=b.actor_id" +
                            " WHERE b.dim_id=(SELECT id FROM " + db.t("dims") + " WHERE name=?)" +
                            " AND b.chunk_x=? AND b.chunk_z=?" +
                            " GROUP BY a.name ORDER BY MAX(b.ts) DESC LIMIT 8")) {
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

    /** Adds "at &lt;x&gt; &lt;z&gt; [dimension]". It comes first in the tree: no player can be called "at", names are longer. */
    private static <T extends com.mojang.brigadier.builder.ArgumentBuilder<CommandSourceStack, T>> T at(T node, boolean player) {
        return node.then(Commands.literal("at")
                .then(Commands.argument("x", IntegerArgumentType.integer())
                    .then(Commands.argument("z", IntegerArgumentType.integer())
                        .executes(c -> rollbackArea(c, player, true))
                        .then(Commands.argument("dimension", DimensionArgument.dimension())
                            .executes(c -> rollbackArea(c, player, true, DimensionArgument.getDimension(c, "dimension")))))));
    }

    private static int rollbackArea(CommandContext<CommandSourceStack> c, boolean player, boolean at) {
        return rollbackArea(c, player, at, c.getSource().getLevel());
    }

    private static int rollbackArea(CommandContext<CommandSourceStack> c, boolean player, boolean at, ServerLevel level) {
        CommandSourceStack src = c.getSource();
        if (notReady(src)) return 0;
        // Works from the console and command blocks too: fall back to the source position.
        BlockPos center = at ? new BlockPos(IntegerArgumentType.getInteger(c, "x"), 0, IntegerArgumentType.getInteger(c, "z"))
                : BlockPos.containing(src.getPosition());
        RollbackService.rollbackArea(level, center, IntegerArgumentType.getInteger(c, "radius"),
                IntegerArgumentType.getInteger(c, "seconds"), player ? StringArgumentType.getString(c, "player") : null,
                src.getTextName(), msg -> reply(src, msg, ChatFormatting.GREEN));
        return 1;
    }

    private static int rollbackChunks(CommandSourceStack src, int radius, int backup) {
        if (notReady(src)) return 0;
        BlockPos center = BlockPos.containing(src.getPosition());
        RollbackService.restoreChunks(src.getLevel(), center.getX() >> 4, center.getZ() >> 4, radius, backup,
                src.getTextName(), msg -> reply(src, msg, ChatFormatting.GREEN));
        return 1;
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

    /** Runs an inventory backup and reports when the data is actually committed. */
    private static void backupInventories(CommandSourceStack src) {
        HistoryKeeper.backups().backupAllInventories("manual", (players, bytes) -> onServerThread(() -> {
            if (players == 0) {
                reply(src, "Inventory backup finished: no players online.", ChatFormatting.GREEN);
            } else {
                reply(src, "Inventory backup finished: " + players + " player(s), " + humanBytes(bytes) + " stored.",
                        ChatFormatting.GREEN);
            }
        }));
    }

    /** Deletes records older than the given number of days and reports the result. */
    private static int purge(CommandSourceStack src, int days) {
        if (days <= 0) {
            reply(src, "Retention is disabled (purge_days = 0). Pass a number of days: /hk purge 30",
                    ChatFormatting.RED);
            return 0;
        }
        reply(src, "Purging records older than " + days + " day(s)...", ChatFormatting.YELLOW);
        CompletableRunner.run(() -> {
            long removed = HistoryKeeper.backups().purge(days);
            onServerThread(() -> {
                reply(src, "Purge finished: " + removed + " record(s) removed.", ChatFormatting.GREEN);
                if (removed > 0 && !HistoryKeeper.db().isMysql()) {
                    reply(src, "Run /hk vacuum to give the freed space back to the disk.", ChatFormatting.GRAY);
                }
            });
        });
        return 1;
    }

    /** Runs a chunk backup and reports how many chunks were captured. */
    private static void backupChunks(CommandSourceStack src) {
        HistoryKeeper.backups().backupActiveChunks(chunks ->
                reply(src, chunks == 0
                        ? "Chunk backup finished: no active chunks to save."
                        : "Chunk backup finished: " + chunks + " chunk(s) captured.", ChatFormatting.GREEN));
    }

    private static void onServerThread(Runnable r) {
        var server = HistoryKeeper.server();
        if (server != null) server.execute(r);
    }

    private static String humanBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(java.util.Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return String.format(java.util.Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    private static void reply(CommandSourceStack src, String msg, ChatFormatting color) {
        src.sendSuccess(() -> Component.literal(msg).withStyle(color), false);
    }

    private HistoryKeeperCommand() { }
}
