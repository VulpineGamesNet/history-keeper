package com.vulpine.historykeeper.cmd;

import com.vulpine.historykeeper.Config;
import com.vulpine.historykeeper.HistoryKeeper;
import com.vulpine.historykeeper.backup.BackupService;
import com.vulpine.historykeeper.backup.RollbackService;
import com.vulpine.historykeeper.db.Database;
import com.vulpine.historykeeper.db.LogWriter;
import com.vulpine.historykeeper.inv.InventoryService;
import com.vulpine.historykeeper.inv.OfflineInventoryView;
import com.vulpine.historykeeper.log.CompletableRunner;
import com.vulpine.historykeeper.log.PlayerIndex;
import com.vulpine.historykeeper.util.BlockUtil;
import com.vulpine.historykeeper.util.Msg;
import net.minecraft.command.CommandBase;
import net.minecraft.command.CommandException;
import net.minecraft.command.ICommand;
import net.minecraft.command.ICommandSender;
import net.minecraft.command.WrongUsageException;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.network.NetHandlerPlayServer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.TextFormatting;
import net.minecraft.world.WorldServer;
import net.minecraftforge.fml.relauncher.ReflectionHelper;

import java.lang.reflect.Field;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Consumer;

/** /historykeeper (aliases /hk, /hkeeper) command tree. */
public final class HistoryKeeperCommand extends CommandBase {

    /** Topic to {usage, what it does, optional note}. */
    private static final Map<String, String[][]> HELP = new LinkedHashMap<>();
    static {
        HELP.put("inspect", new String[][]{
                {"/hk inspect", "Toggle inspector mode.",
                        "While on, breaking or right-clicking a block shows its history instead of using it."},
                {"/hk inspect block <x> <y> <z> [page]", "History of one block: who broke, placed, or opened it.",
                        "Click the [Next] and [Prev] buttons in chat to page through."},
                {"/hk inspect player <name> [page]", "Everything a player did, newest first.", null},
                {"/hk inspect block|player ... export", "Save that history as a CSV file on the server.",
                        "Same as the [Export] button."},
                {"/hk chunk", "Backups and recent builders for the chunk you are standing in.", null},
                {"/hk player <name>", "List that player's stored inventory backups.",
                        "The numbers shown are what you pass to /hk rollback player."}});
        HELP.put("rollback", new String[][]{
                {"/hk rollback area <radius> <seconds> [player] [at <x> <z> [dimension]]", "Undo logged block changes around you.",
                        "radius is in blocks, seconds is how far back in time. Add a name to only undo that player. "
                        + "\"at\" does it somewhere else; the console needs it."},
                {"/hk rollback chunk <radius> <backup>", "Restore whole chunks from a snapshot.",
                        "radius 0 = just your chunk, 1 = the 3x3 around you. backup 1 = most recent."},
                {"/hk rollback player <name> <backup> [enderchest]", "Restore a player's inventory snapshot.",
                        "The player must be online. Their current items are snapshotted first."},
                {"/hk undo", "Revert the last rollback.", null}});
        HELP.put("backup", new String[][]{
                {"/hk backup all", "Back up online players' inventories and their active chunks now.", null},
                {"/hk backup players", "Back up online players' inventories only.", null},
                {"/hk backup chunks", "Snapshot the chunks around online players.",
                        "Chunk snapshots are large; automatic ones are off by default."},
                {"/hk purge [days]", "Delete every record older than the given number of days.",
                        "Without a number it uses purge_days from the config (default 30)."},
                {"/hk vacuum", "Give space freed by a purge back to the disk.",
                        "SQLite never shrinks its file on its own. Run this after a big purge."}});
        HELP.put("inventory", new String[][]{
                {"/hk inventory <name>", "Open a player's inventory, online or offline.",
                        "You can edit it; changes are saved when you close the screen."},
                {"/hk enderchest <name>", "Open a player's ender chest, online or offline.", null},
                {"/hk baubles <name>", "Look at a player's Baubles slots, online or offline.",
                        "Read-only. Chat lists which slot holds what. Needs the Baubles mod on the server."}});
        HELP.put("admin", new String[][]{
                {"/hk status", "Show queue size, rows written, backups, and memory use.", null},
                {"/hk pause", "Stop recording new events.", "Lookups and rollbacks keep working."},
                {"/hk resume", "Start recording again.", null},
                {"/hk reload", "Reload config/historykeeper.toml without restarting.", null}});
    }

    private static final Field CHAT_SPAM = chatSpamField();

    private static Field chatSpamField() {
        try {
            return ReflectionHelper.findField(NetHandlerPlayServer.class, "chatSpamThresholdCount", "field_147374_l");
        } catch (RuntimeException e) {
            HistoryKeeper.LOGGER.warn("[HistoryKeeper] chat spam counter not reachable ({}); rapid clicks on "
                    + "[Next] can get a non-op kicked for spamming", e.toString());
            return null;
        }
    }

    /**
     * Pagination, export and help are chat buttons, so every click is a chat command, and vanilla
     * adds 20 to the sender's spam counter for each (kick above 200, ops exempt). Hand the 20 back
     * for our own commands, before vanilla adds it. Only for a sender who may use the command, and
     * flooring at 0 means no credit can be banked.
     */
    public static void refundSpam(ICommand command, ICommandSender sender) {
        if (CHAT_SPAM == null || !(command instanceof HistoryKeeperCommand) || !(sender instanceof EntityPlayerMP)) return;
        EntityPlayerMP sp = (EntityPlayerMP) sender;
        if (sp.connection == null || !command.checkPermission(sp.getServer(), sp)) return;
        try {
            CHAT_SPAM.setInt(sp.connection, Math.max(0, CHAT_SPAM.getInt(sp.connection) - 20));
        } catch (IllegalAccessException ignored) { }
    }

    @Override public String getName() { return "historykeeper"; }
    @Override public List<String> getAliases() { return Arrays.asList("hk", "hkeeper"); }
    @Override public int getRequiredPermissionLevel() { return 2; }
    @Override public String getUsage(ICommandSender sender) { return "/hk help"; }

    // ---------- parsing ----------

    @Override
    public void execute(MinecraftServer server, ICommandSender src, String[] args) throws CommandException {
        String sub = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "help": help(src, args.length > 1 ? args[1] : null); break;
            case "status": status(src); break;
            case "pause": setPaused(src, true); break;
            case "resume": setPaused(src, false); break;
            case "reload":
                Config.reload();
                reply(src, "Configuration reloaded.", TextFormatting.GREEN);
                break;
            case "purge": purge(src, args.length > 1 ? parseInt(args[1], 1) : Config.get().purgeDays); break;
            case "vacuum": vacuum(src); break;
            case "inspect": inspect(src, args); break;
            case "player": listBackups(src, arg(args, 1, "/hk player <name>")); break;
            case "chunk": chunkInfo(src); break;
            case "inventory":
            case "enderchest": openInv(getCommandSenderAsPlayer(src), arg(args, 1, "/hk " + sub + " <name>"), sub); break;
            case "baubles": openBaubles(getCommandSenderAsPlayer(src), arg(args, 1, "/hk baubles <name>")); break;
            case "backup": backup(src, arg(args, 1, "/hk backup <all|players|chunks>")); break;
            case "rollback": rollback(src, args); break;
            case "undo":
                if (ready(src)) RollbackService.undo(msg -> reply(src, msg, TextFormatting.GREEN));
                break;
            default: throw new WrongUsageException("/hk help");
        }
    }

    private static String arg(String[] args, int i, String usage) throws WrongUsageException {
        if (args.length <= i) throw new WrongUsageException(usage);
        return args[i];
    }

    private static void inspect(ICommandSender src, String[] args) throws CommandException {
        if (args.length == 1) {
            boolean on = Inspector.toggle(getCommandSenderAsPlayer(src));
            reply(src, on ? "Inspector enabled. Break or right-click a block to see its history." : "Inspector disabled.",
                    on ? TextFormatting.GREEN : TextFormatting.YELLOW);
            return;
        }
        if (!ready(src)) return;
        if (args[1].equalsIgnoreCase("block")) {
            arg(args, 4, "/hk inspect block <x> <y> <z> [page|export]");
            BlockPos pos = parseBlockPos(src, args, 2, false);
            WorldServer world = (WorldServer) src.getEntityWorld();
            if (args.length > 5 && args[5].equalsIgnoreCase("export")) Inspector.exportBlock(src, world, pos);
            else Inspector.showBlock(src, world, pos, args.length > 5 ? parseInt(args[5], 1) : 1);
        } else if (args[1].equalsIgnoreCase("player")) {
            String target = arg(args, 2, "/hk inspect player <name> [page|export]");
            if (args.length > 3 && args[3].equalsIgnoreCase("export")) Inspector.exportPlayer(src, target);
            else Inspector.showPlayer(src, target, args.length > 3 ? parseInt(args[3], 1) : 1);
        } else {
            throw new WrongUsageException("/hk inspect [block|player]");
        }
    }

    private static void rollback(ICommandSender src, String[] args) throws CommandException {
        String what = arg(args, 1, "/hk rollback <area|chunk|player>").toLowerCase(Locale.ROOT);
        if (!ready(src)) return;
        switch (what) {
            case "area": rollbackArea(src, args); break;
            case "chunk": {
                String usage = "/hk rollback chunk <radius> <backup>";
                int radius = parseInt(arg(args, 2, usage), 0, 8), backup = parseInt(arg(args, 3, usage), 1);
                // The console sits at 0 0 of the overworld, which is never what was meant.
                BlockPos at = getCommandSenderAsPlayer(src).getPosition();
                int side = 2 * radius + 1;
                reply(src, "Restoring " + side * side + " chunk(s) from backup #" + backup + "...", TextFormatting.YELLOW);
                RollbackService.restoreChunks((WorldServer) src.getEntityWorld(), at.getX() >> 4, at.getZ() >> 4, radius, backup,
                        src.getName(), msg -> reply(src, msg, TextFormatting.GREEN));
                break;
            }
            case "player": {
                String usage = "/hk rollback player <name> <backup> [enderchest]";
                String target = arg(args, 2, usage);
                int backup = parseInt(arg(args, 3, usage), 1);
                rollbackPlayer(src, target, backup, args.length > 4 && args[4].equalsIgnoreCase("enderchest") ? "enderchest" : "inventory");
                break;
            }
            default: throw new WrongUsageException("/hk rollback <area|chunk|player>");
        }
    }

    private static void rollbackArea(ICommandSender src, String[] args) throws CommandException {
        String usage = "/hk rollback area <radius> <seconds> [player] [at <x> <z> [dimension]]";
        int radius = parseInt(arg(args, 2, usage), 0, 128), seconds = parseInt(arg(args, 3, usage), 1);
        int next = 4;
        String player = null;
        // a player called "at" cannot exist: names have at least three characters
        if (args.length > next && !args[next].equalsIgnoreCase("at")) player = args[next++];
        WorldServer world = (WorldServer) src.getEntityWorld();
        BlockPos center;
        if (args.length > next) {
            if (!args[next].equalsIgnoreCase("at")) throw new WrongUsageException(usage);
            center = new BlockPos(parseInt(arg(args, next + 1, usage)), 0, parseInt(arg(args, next + 2, usage)));
            if (args.length > next + 3) {
                world = BlockUtil.world(args[next + 3]);
                if (world == null) throw new CommandException("Unknown dimension: " + args[next + 3]);
            }
        } else if (src.getCommandSenderEntity() == null) {
            throw new WrongUsageException("/hk rollback area <radius> <seconds> [player] at <x> <z> [dimension]");
        } else {
            center = src.getPosition();
        }
        RollbackService.rollbackArea(world, center, radius, seconds, player, src.getName(),
                msg -> reply(src, msg, TextFormatting.GREEN));
    }

    @Override
    public List<String> getTabCompletions(MinecraftServer server, ICommandSender sender, String[] args, BlockPos pos) {
        String first = args[0].toLowerCase(Locale.ROOT), second = args.length > 1 ? args[1].toLowerCase(Locale.ROOT) : "";
        if (args.length == 1) {
            return getListOfStringsMatchingLastWord(args, "help", "status", "pause", "resume", "reload", "purge", "vacuum",
                    "inspect", "player", "chunk", "inventory", "enderchest", "baubles", "backup", "rollback", "undo");
        }
        if (args.length == 2) {
            switch (first) {
                case "help": return getListOfStringsMatchingLastWord(args, HELP.keySet());
                case "inspect": return getListOfStringsMatchingLastWord(args, "block", "player");
                case "backup": return getListOfStringsMatchingLastWord(args, "all", "players", "chunks");
                case "rollback": return getListOfStringsMatchingLastWord(args, "area", "chunk", "player");
                case "player": case "inventory": case "enderchest": case "baubles":
                    return getListOfStringsMatchingLastWord(args, players(server));
                default: return Collections.emptyList();
            }
        }
        if (first.equals("inspect") && second.equals("block") && args.length <= 5) {
            return getTabCompletionCoordinate(args, 2, pos);
        }
        if (args.length == 3 && second.equals("player") && (first.equals("inspect") || first.equals("rollback"))) {
            return getListOfStringsMatchingLastWord(args, players(server));
        }
        if (first.equals("rollback") && second.equals("area")) {
            if (args.length == 5) {
                Collection<String> names = players(server);
                names.add("at");
                return getListOfStringsMatchingLastWord(args, names);
            }
            if (args.length == 6 && !args[4].equalsIgnoreCase("at")) return getListOfStringsMatchingLastWord(args, "at");
        }
        if (first.equals("rollback") && second.equals("player") && args.length == 5) {
            return getListOfStringsMatchingLastWord(args, "enderchest");
        }
        return Collections.emptyList();
    }

    /** Online players plus names seen before: these commands mostly target offline players. */
    private static Collection<String> players(MinecraftServer server) {
        Collection<String> names = new TreeSet<>(Arrays.asList(server.getOnlinePlayerNames()));
        names.addAll(PlayerIndex.knownNames());
        return names;
    }

    // ---------- implementations ----------

    private static void help(ICommandSender src, String topic) {
        String key = topic == null ? null : topic.toLowerCase(Locale.ROOT);
        String[][] entries = key == null ? null : HELP.get(key);
        if (entries != null) {
            reply(src, "---- History Keeper: " + key + " ----", TextFormatting.GOLD);
            for (String[] h : entries) {
                reply(src, h[0], TextFormatting.YELLOW);
                reply(src, "  " + h[1], TextFormatting.WHITE);
                if (h[2] != null) reply(src, "  " + h[2], TextFormatting.GRAY);
            }
            return;
        }
        if (topic == null) {
            reply(src, "---- History Keeper ----", TextFormatting.GOLD);
            reply(src, "Records what happens on the server so you can look it up and undo it.", TextFormatting.GRAY);
        } else {
            reply(src, "No help topic called '" + topic + "'.", TextFormatting.RED);
        }
        ITextComponent topics = Msg.text("Topics:", TextFormatting.GRAY);
        for (String t : HELP.keySet()) topics.appendText(" ").appendSibling(Msg.button(t, "/hk help " + t));
        Msg.send(src, topics);
        if (topic == null) reply(src, "Aliases: /historykeeper, /hk, /hkeeper", TextFormatting.DARK_GRAY);
    }

    private static void status(ICommandSender src) {
        LogWriter w = HistoryKeeper.writer();
        Database db = HistoryKeeper.db();
        Config cfg = Config.get();
        reply(src, "---- History Keeper ----", TextFormatting.GOLD);
        reply(src, "Storage: " + cfg.storageType + (db != null && db.isMysql() ? " (remote)" : " (local file)"), TextFormatting.GRAY);
        reply(src, "State: " + (HistoryKeeper.isFailed() ? "FAILED (database unavailable)" : HistoryKeeper.isPaused() ? "PAUSED" : "running"),
                HistoryKeeper.active() ? TextFormatting.GREEN : TextFormatting.RED);
        if (w != null) {
            reply(src, "Queue: " + w.queueSize() + " | written: " + w.writtenCount() + " | dropped: " + w.droppedCount()
                    + " | filtered: " + w.filteredCount(), TextFormatting.GRAY);
            reply(src, "Writer threads: " + w.threadCount() + " | last flush: " + w.lastFlushMicros() + "us", TextFormatting.GRAY);
            blacklist(src, "Actors not recorded", cfg.actorBlacklist);
            blacklist(src, "Dimensions not recorded", cfg.dimensionBlacklist);
            blacklist(src, "Machine and explosion breaks not recorded in", cfg.dimensionBreakBlacklist);
        }
        BackupService b = HistoryKeeper.backups();
        if (b != null) {
            reply(src, "Last inventory backup: " + (b.lastInventoryBackup() == 0 ? "never" : Inspector.ago(b.lastInventoryBackup())), TextFormatting.GRAY);
            reply(src, "Last chunk backup: " + (b.lastChunkBackup() == 0 ? "never" : Inspector.ago(b.lastChunkBackup())), TextFormatting.GRAY);
        }
        Runtime rt = Runtime.getRuntime();
        reply(src, "Memory: " + ((rt.totalMemory() - rt.freeMemory()) >> 20) + "/" + (rt.maxMemory() >> 20) + " MB", TextFormatting.GRAY);
    }

    private static void blacklist(ICommandSender src, String what, List<String> entries) {
        if (!entries.isEmpty()) reply(src, what + ": " + String.join(", ", entries), TextFormatting.GRAY);
    }

    private static void setPaused(ICommandSender src, boolean paused) {
        if (HistoryKeeper.isFailed()) { ready(src); return; }
        HistoryKeeper.setPaused(paused);
        reply(src, paused ? "Logging paused." : "Logging resumed.", paused ? TextFormatting.YELLOW : TextFormatting.GREEN);
    }

    private static void purge(ICommandSender src, int days) {
        if (!ready(src)) return;
        if (days <= 0) {
            reply(src, "Retention is disabled (purge_days = 0). Pass a number of days: /hk purge 30", TextFormatting.RED);
            return;
        }
        if (!HistoryKeeper.active()) {
            reply(src, "Logging is paused; /hk resume first.", TextFormatting.RED);
            return;
        }
        reply(src, "Purging records older than " + days + " day(s)...", TextFormatting.YELLOW);
        CompletableRunner.run(() -> {
            long removed = HistoryKeeper.backups().purge(days);
            reply(src, "Purge finished: " + removed + " record(s) removed.", TextFormatting.GREEN);
            if (removed > 0 && !HistoryKeeper.db().isMysql()) {
                reply(src, "Run /hk vacuum to give the freed space back to the disk.", TextFormatting.GRAY);
            }
        });
    }

    private static void vacuum(ICommandSender src) {
        if (!ready(src)) return;
        reply(src, "Compacting the database, this can take a while on a large file...", TextFormatting.YELLOW);
        CompletableRunner.run(() -> {
            Database db = HistoryKeeper.db();
            long before = db.sizeOnDisk();
            boolean ok = db.vacuum();
            long after = db.sizeOnDisk();
            if (!ok) reply(src, "Compaction failed; see the server log.", TextFormatting.RED);
            else reply(src, "Compaction finished" + (before > 0 && after > 0
                    ? ": " + humanBytes(before) + " -> " + humanBytes(after) : "") + ".", TextFormatting.GREEN);
        });
    }

    /** Resolves a player name off-thread, then runs the action back on the server thread. */
    private static void resolve(ICommandSender src, String target, Consumer<UUID> action) {
        CompletableRunner.run(() -> {
            UUID id = PlayerIndex.resolve(target);
            if (id == null) reply(src, "Unknown player: " + target, TextFormatting.RED);
            else HistoryKeeper.onServerThread(() -> action.accept(id));
        });
    }

    private static void openInv(EntityPlayerMP viewer, String target, String kind) {
        resolve(viewer, target, id -> {
            boolean here = viewer.getServer().getPlayerList().getPlayerByUUID(id) != null;
            CompletableRunner.run(() -> {
                NBTTagCompound snapshot = here ? null : InventoryService.load(id, kind, 1);
                HistoryKeeper.onServerThread(() -> {
                    if (OfflineInventoryView.open(viewer, id, target, kind, snapshot)) {
                        LogWriter.log("admin", viewer.getName(), "opened " + kind, target);
                    } else {
                        reply(viewer, "No " + kind + " data found for " + target + ".", TextFormatting.RED);
                    }
                });
            });
        });
    }

    private static void openBaubles(EntityPlayerMP viewer, String target) {
        resolve(viewer, target, id -> {
            List<String> lines = OfflineInventoryView.openBaubles(viewer, id, target);
            if (lines == null) {
                reply(viewer, "No Baubles slots found for " + target + " (Baubles is not installed, or nothing is saved for them).",
                        TextFormatting.RED);
                return;
            }
            reply(viewer, "---- Baubles of " + target + " ----", TextFormatting.GOLD);
            if (lines.isEmpty()) reply(viewer, "All slots are empty.", TextFormatting.GRAY);
            for (String line : lines) reply(viewer, line, TextFormatting.GRAY);
            LogWriter.log("admin", viewer.getName(), "opened baubles", target);
        });
    }

    private static void listBackups(ICommandSender src, String target) {
        if (!ready(src)) return;
        CompletableRunner.run(() -> {
            UUID id = PlayerIndex.resolve(target);
            if (id == null) { reply(src, "Unknown player: " + target, TextFormatting.RED); return; }
            reply(src, "---- Backups for " + target + " ----", TextFormatting.GOLD);
            List<InventoryService.BackupInfo> found = InventoryService.list(id, "inventory", 10);
            if (found.isEmpty()) { reply(src, "No backups stored yet.", TextFormatting.GRAY); return; }
            int i = 1;
            for (InventoryService.BackupInfo b : found) {
                reply(src, "#" + i++ + " " + Inspector.time(b.ts) + " (" + Inspector.ago(b.ts) + ") "
                        + (b.reason == null ? "" : b.reason), TextFormatting.GRAY);
            }
            reply(src, "Restore with /hk rollback player " + target + " <number>", TextFormatting.YELLOW);
        });
    }

    private static void chunkInfo(ICommandSender src) throws CommandException {
        EntityPlayerMP sp = getCommandSenderAsPlayer(src);
        if (!ready(src)) return;
        int cx = sp.getPosition().getX() >> 4, cz = sp.getPosition().getZ() >> 4;
        String dim = BlockUtil.dimKey(sp.world);
        Database db = HistoryKeeper.db();
        CompletableRunner.run(() -> {
            List<String> lines = db.withQuiet(c -> {
                List<String> out = new ArrayList<>();
                try (PreparedStatement ps = c.prepareStatement("SELECT ts,reason FROM " + db.t("chunk_backups") +
                        " WHERE dimension=? AND chunk_x=? AND chunk_z=? ORDER BY ts DESC LIMIT 5")) {
                    ps.setString(1, dim); ps.setInt(2, cx); ps.setInt(3, cz);
                    try (ResultSet rs = ps.executeQuery()) {
                        for (int i = 1; rs.next(); i++) {
                            out.add("#" + i + " " + Inspector.time(rs.getLong(1)) + " (" + rs.getString(2) + ")");
                        }
                    }
                }
                if (out.isEmpty()) out.add("No chunk backups stored.");
                try (PreparedStatement ps = c.prepareStatement("SELECT a.name FROM " + db.t("blocks") + " b" +
                        " JOIN " + db.t("actors") + " a ON a.id=b.actor_id" +
                        " WHERE b.dim_id=(SELECT id FROM " + db.t("dims") + " WHERE name=?)" +
                        " AND b.chunk_x=? AND b.chunk_z=? GROUP BY a.name ORDER BY MAX(b.ts) DESC LIMIT 8")) {
                    ps.setString(1, dim); ps.setInt(2, cx); ps.setInt(3, cz);
                    try (ResultSet rs = ps.executeQuery()) {
                        List<String> names = new ArrayList<>();
                        while (rs.next()) names.add(rs.getString(1));
                        if (!names.isEmpty()) out.add("Recent builders: " + String.join(", ", names));
                    }
                }
                return out;
            }, Collections.emptyList());
            reply(src, "---- Chunk " + cx + ", " + cz + " (" + dim + ") ----", TextFormatting.GOLD);
            for (String l : lines) reply(src, l, TextFormatting.GRAY);
        });
    }

    private static void backup(ICommandSender src, String what) throws CommandException {
        boolean players = what.equalsIgnoreCase("players") || what.equalsIgnoreCase("all");
        boolean chunks = what.equalsIgnoreCase("chunks") || what.equalsIgnoreCase("all");
        if (!players && !chunks) throw new WrongUsageException("/hk backup <all|players|chunks>");
        if (!ready(src)) return;
        reply(src, "Backup started...", TextFormatting.YELLOW);
        if (players) {
            HistoryKeeper.backups().backupAllInventories("manual", (n, bytes) -> reply(src, "Inventory backup finished: "
                    + (n == 0 ? "no players online." : n + " player(s), " + humanBytes(bytes) + " stored."), TextFormatting.GREEN));
        }
        if (chunks) {
            HistoryKeeper.backups().backupActiveChunks("manual", n -> reply(src, "Chunk backup finished: "
                    + (n == 0 ? "no active chunks to save." : n + " chunk(s) captured."), TextFormatting.GREEN));
        }
    }

    private static void rollbackPlayer(ICommandSender src, String target, int backup, String kind) {
        resolve(src, target, id -> CompletableRunner.run(() -> {
            NBTTagCompound snapshot = InventoryService.load(id, kind, backup);
            HistoryKeeper.onServerThread(() -> {
                EntityPlayerMP sp = HistoryKeeper.server().getPlayerList().getPlayerByUUID(id);
                if (sp == null) {
                    reply(src, target + " must be online to restore their " + kind + ".", TextFormatting.RED);
                } else if (snapshot == null) {
                    reply(src, "No " + kind + " backup #" + backup + " for " + target + ".", TextFormatting.RED);
                } else {
                    InventoryService.restore(sp, kind, snapshot);
                    LogWriter.log("admin", src.getName(), "restored " + kind + " backup #" + backup, target);
                    reply(src, "Restored " + kind + " backup #" + backup + " for " + target + ".", TextFormatting.GREEN);
                }
            });
        }));
    }

    // ---------- helpers ----------

    /** Guards commands that need a live database; reports why when it is missing. */
    private static boolean ready(ICommandSender src) {
        if (HistoryKeeper.backups() != null && HistoryKeeper.db() != null) return true;
        reply(src, "History Keeper failed to start its database; check the server log.", TextFormatting.RED);
        return false;
    }

    private static String humanBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    private static void reply(ICommandSender src, String msg, TextFormatting color) { Msg.send(src, msg, color); }
}
