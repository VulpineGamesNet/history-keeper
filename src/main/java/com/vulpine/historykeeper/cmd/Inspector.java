package com.vulpine.historykeeper.cmd;

import com.vulpine.historykeeper.Config;
import com.vulpine.historykeeper.HistoryKeeper;
import com.vulpine.historykeeper.db.Database;
import com.vulpine.historykeeper.db.Dicts;
import com.vulpine.historykeeper.log.CompletableRunner;
import com.vulpine.historykeeper.log.ContainerTracker;
import com.vulpine.historykeeper.log.HopperLog;
import com.vulpine.historykeeper.util.BlockUtil;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.properties.ChestType;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Inspector mode plus paginated chat output and CSV export for block and player history. */
public final class Inspector {
    public static final int PAGE_SIZE = 8;
    /** Per source table, like the on-screen limits. Bounds memory and file size on a huge history. */
    private static final int EXPORT_LIMIT = 5000;
    /**
     * A click event travels as one NBT string, which holds at most 65535 bytes of modified UTF-8;
     * going over fails the packet encode and disconnects the player. Modified UTF-8 is never more
     * than 1.5x plain UTF-8, so this stays clear of it.
     */
    private static final int COPY_MAX_BYTES = 32_000;
    private static final Set<UUID> INSPECTING = ConcurrentHashMap.newKeySet();

    public static boolean isInspecting(ServerPlayer sp) { return INSPECTING.contains(sp.getUUID()); }

    public static boolean toggle(ServerPlayer sp) {
        UUID id = sp.getUUID();
        if (INSPECTING.remove(id)) return false;
        INSPECTING.add(id);
        return true;
    }

    public static void clear(UUID id) { INSPECTING.remove(id); }

    private record Entry(long ts, String actor, String action, String detail) { }

    // ---------- block history ----------

    public static void showBlock(ServerPlayer viewer, ServerLevel level, BlockPos pos, int page) {
        Database db = HistoryKeeper.db();
        if (db == null) { viewer.sendSystemMessage(err("Database is not available.")); return; }
        String dim = BlockUtil.dimKey(level);
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();

        BlockPos other = otherHalf(level, pos);
        List<Entry> pending = new ArrayList<>();
        HopperLog.pending(dim, pos, other, (ts, actor, item, n, by) -> pending.add(containerEntry(ts, actor, item, n, by)));
        CompletableRunner.run(() -> {
            List<Entry> rows;
            String empty = null;
            try {
                rows = blockRows(db, dim, pos, other, 200, pending);
                if (rows.isEmpty()) empty = whyEmpty(db, dim);
            } catch (SQLException e) {
                HistoryKeeper.LOGGER.error("[HistoryKeeper] block lookup failed", e);
                onServer(() -> viewer.sendSystemMessage(err("Lookup failed; see the server log.")));
                return;
            }
            send(viewer, "Block " + x + ", " + y + ", " + z, rows, page,
                    "/hk inspect block " + x + " " + y + " " + z, empty);
        });
    }

    public static void exportBlock(CommandSourceStack src, ServerLevel level, BlockPos pos) {
        Database db = HistoryKeeper.db();
        if (db == null) { src.sendFailure(err("Database is not available.")); return; }
        String dim = BlockUtil.dimKey(level);
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();

        BlockPos other = otherHalf(level, pos);
        List<Entry> pending = new ArrayList<>();
        HopperLog.pending(dim, pos, other, (ts, actor, item, n, by) -> pending.add(containerEntry(ts, actor, item, n, by)));
        CompletableRunner.run(() -> {
            try {
                export(src, "block_" + x + "_" + y + "_" + z, blockRows(db, dim, pos, other, EXPORT_LIMIT, pending));
            } catch (SQLException e) {
                HistoryKeeper.LOGGER.error("[HistoryKeeper] block lookup failed", e);
                onServer(() -> src.sendFailure(err("Lookup failed; see the server log.")));
            }
        });
    }

    private static void onServer(Runnable r) {
        var server = HistoryKeeper.server();
        if (server != null) server.execute(r);
    }

    /** The other half of a double chest, or pos itself. Container rows sit on only one of the two. */
    private static BlockPos otherHalf(ServerLevel level, BlockPos pos) {
        var state = level.getBlockState(pos);
        return state.getBlock() instanceof ChestBlock && state.hasProperty(ChestBlock.TYPE)
                && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE
                ? pos.relative(ChestBlock.getConnectedDirection(state)) : pos;
    }

    /** An empty history does not mean nothing happened, so say what is not on record. */
    private static String whyEmpty(Database db, String dim) throws SQLException {
        if (!Config.get().dimensionAllowed(dim)) {
            return "No records found. Nothing is recorded in " + dim + " (dimension_blacklist).";
        }
        Long oldest = db.with(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT MIN(ts) FROM " + db.t("blocks"));
                 ResultSet rs = ps.executeQuery()) {
                long ts = rs.next() ? rs.getLong(1) : 0;
                return ts == 0 ? null : ts;
            }
        });
        return "No records found." + (oldest == null ? "" : " History goes back to " + time(oldest) + ".")
                + (Config.get().breaksAllowed(dim) ? "" : " Blocks broken by quarries are not recorded in this dimension.");
    }

    private static Entry containerEntry(long ts, String actor, String item, int amount, String container) {
        String what = Math.abs(amount) + "x " + item;
        String by = container == null ? "" : container;
        if (by.startsWith(HopperLog.FROM_PLAYER)) return new Entry(ts, actor, "lost to hopper", what);
        if (by.startsWith(HopperLog.TO_PLAYER)) return new Entry(ts, actor, "got from hopper", what);
        if (by.startsWith(HopperLog.PICKED_UP)) return new Entry(ts, actor, "dropped, hopper took", what);
        return new Entry(ts, actor, amount < 0 ? "took" : "put", what);
    }

    /** What to show for a block row: the block that went, the one that came, or both. */
    private static String states(String action, String old, String now) {
        String was = BlockUtil.displayName(old), is = BlockUtil.displayName(now);
        if (now == null) return was;
        if (old == null || was.equals("minecraft:air") || "place".equals(action)) return is;
        return was + " -> " + is;
    }

    /**
     * Newest first. limit applies to each source table, so up to 3x limit rows come back. Only
     * things that happened to the block: chat, commands, sessions, drops and the like are stored
     * with the player's position and belong to the player history.
     */
    private static List<Entry> blockRows(Database db, String dim, BlockPos pos, BlockPos other, int limit,
                                         List<Entry> pending) throws SQLException {
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        List<Entry> rows = new ArrayList<>(pending);
        db.with(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT b.ts,a.name,b.action,os.state,ns.state,b.rolled_back FROM " + db.t("blocks") + " b" +
                    " JOIN " + db.t("actors") + " a ON a.id=b.actor_id" +
                    " LEFT JOIN " + db.t("states") + " os ON os.id=b.old_state_id" +
                    " LEFT JOIN " + db.t("states") + " ns ON ns.id=b.new_state_id" +
                    " WHERE b.dim_id=(SELECT id FROM " + db.t("dims") + " WHERE name=?)" +
                    " AND b.x=? AND b.y=? AND b.z=? ORDER BY b.ts DESC, b.id DESC LIMIT " + limit)) {
                ps.setString(1, dim); ps.setInt(2, x); ps.setInt(3, y); ps.setInt(4, z);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String act = Dicts.actionName(rs.getInt(3));
                        rows.add(new Entry(rs.getLong(1), rs.getString(2),
                                act + (rs.getInt(6) == 1 ? " (rolled back)" : ""),
                                states(act, rs.getString(4), rs.getString(5))));
                    }
                }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT ts,actor,item,amount,container FROM " + db.t("container_tx") +
                    " WHERE dimension=? AND y=? AND ((x=? AND z=?) OR (x=? AND z=?))" +
                    " AND (container IS NULL OR container NOT LIKE '" + ContainerTracker.NO_BLOCK + "%')" +
                    " ORDER BY ts DESC LIMIT " + limit)) {
                bindHalves(ps, dim, pos, other);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        rows.add(containerEntry(rs.getLong(1), rs.getString(2), rs.getString(3),
                                rs.getInt(4), rs.getString(5)));
                    }
                }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT ts,actor,category,detail FROM " + db.t("actions") +
                    " WHERE dimension=? AND y=? AND ((x=? AND z=?) OR (x=? AND z=?))" +
                    " AND category IN ('containers','interactions','explosions')" +
                    " AND (target IS NULL OR target NOT LIKE '" + ContainerTracker.NO_BLOCK + "%')" +
                    " ORDER BY ts DESC LIMIT " + limit)) {
                bindHalves(ps, dim, pos, other);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        rows.add(new Entry(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)));
                    }
                }
            }
            return null;
        });

        rows.sort((a, b) -> Long.compare(b.ts(), a.ts()));
        return rows;
    }

    private static void bindHalves(PreparedStatement ps, String dim, BlockPos pos, BlockPos other) throws SQLException {
        ps.setString(1, dim);
        ps.setInt(2, pos.getY());
        ps.setInt(3, pos.getX()); ps.setInt(4, pos.getZ());
        ps.setInt(5, other.getX()); ps.setInt(6, other.getZ());
    }

    // ---------- player history ----------

    public static void showPlayer(ServerPlayer viewer, String targetName, int page) {
        Database db = HistoryKeeper.db();
        if (db == null) { viewer.sendSystemMessage(err("Database is not available.")); return; }

        CompletableRunner.run(() -> send(viewer, "History of " + targetName,
                playerRows(db, targetName, 300), page, "/hk inspect player " + targetName, null));
    }

    public static void exportPlayer(CommandSourceStack src, String targetName) {
        Database db = HistoryKeeper.db();
        if (db == null) { src.sendFailure(err("Database is not available.")); return; }

        CompletableRunner.run(() -> export(src, "player_" + targetName, playerRows(db, targetName, EXPORT_LIMIT)));
    }

    /** Newest first. limit applies to each source table, so up to 2x limit rows come back. */
    private static List<Entry> playerRows(Database db, String targetName, int limit) {
        List<Entry> rows = new ArrayList<>();
        db.withQuiet(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT b.ts,b.action,b.x,b.y,b.z,os.state,ns.state FROM " + db.t("blocks") + " b" +
                    " LEFT JOIN " + db.t("states") + " os ON os.id=b.old_state_id" +
                    " LEFT JOIN " + db.t("states") + " ns ON ns.id=b.new_state_id" +
                    " WHERE b.actor_id=(SELECT id FROM " + db.t("actors") + " WHERE name=?)" +
                    " ORDER BY b.ts DESC, b.id DESC LIMIT " + limit)) {
                ps.setString(1, targetName);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String act = Dicts.actionName(rs.getInt(2));
                        rows.add(new Entry(rs.getLong(1), targetName, act,
                                states(act, rs.getString(6), rs.getString(7)) + " @ " + rs.getInt(3) + "," + rs.getInt(4) + "," + rs.getInt(5)));
                    }
                }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT ts,item,amount,container,x,y,z FROM " + db.t("container_tx") +
                    " WHERE actor=? ORDER BY ts DESC LIMIT " + limit)) {
                ps.setString(1, targetName);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Entry e = containerEntry(rs.getLong(1), targetName, rs.getString(2), rs.getInt(3), rs.getString(4));
                        rows.add(new Entry(e.ts(), e.actor(), e.action(),
                                e.detail() + " @ " + rs.getInt(5) + "," + rs.getInt(6) + "," + rs.getInt(7)));
                    }
                }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT ts,category,detail,target,x,y,z FROM " + db.t("actions") +
                    " WHERE actor=? ORDER BY ts DESC LIMIT " + limit)) {
                ps.setString(1, targetName);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String detail = rs.getString(3);
                        String target = rs.getString(4);
                        rows.add(new Entry(rs.getLong(1), targetName, rs.getString(2),
                                (target != null ? target + " " : "") + (detail == null ? "" : detail)));
                    }
                }
            }
            return null;
        }, null);

        rows.sort((a, b) -> Long.compare(b.ts(), a.ts()));
        return rows;
    }

    // ---------- rendering ----------

    private static void send(ServerPlayer viewer, String header, List<Entry> rows, int page, String pageCmd, String empty) {
        var server = HistoryKeeper.server();
        if (server == null) return;
        server.execute(() -> {
            int pages = Math.max(1, (rows.size() + PAGE_SIZE - 1) / PAGE_SIZE);
            int p = Math.min(Math.max(1, page), pages);
            viewer.sendSystemMessage(Component.literal("---- ").withStyle(ChatFormatting.DARK_GRAY)
                    .append(Component.literal(header).withStyle(ChatFormatting.GOLD))
                    .append(Component.literal(" (page " + p + "/" + pages + ") ----").withStyle(ChatFormatting.DARK_GRAY)));
            if (rows.isEmpty()) {
                viewer.sendSystemMessage(Component.literal(empty == null ? "No records found." : empty)
                        .withStyle(ChatFormatting.GRAY));
                return;
            }
            int from = (p - 1) * PAGE_SIZE;
            int to = Math.min(rows.size(), from + PAGE_SIZE);
            for (Entry e : rows.subList(from, to)) {
                viewer.sendSystemMessage(Component.literal(ago(e.ts()) + " ").withStyle(ChatFormatting.GRAY)
                        .append(Component.literal(e.actor()).withStyle(ChatFormatting.AQUA))
                        .append(Component.literal(" " + e.action() + " ").withStyle(ChatFormatting.YELLOW))
                        .append(Component.literal(e.detail() == null ? "" : e.detail()).withStyle(ChatFormatting.WHITE))
                        .withStyle(s -> s.withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                                Component.literal(time(e.ts()))))));
            }
            MutableComponent nav = Component.literal("");
            if (p > 1) nav.append(button("<< Prev", pageCmd + " " + (p - 1))).append("  ");
            if (p < pages) nav.append(button("Next >>", pageCmd + " " + (p + 1))).append("  ");
            nav.append(button("Export", pageCmd + " export"));
            viewer.sendSystemMessage(nav);
        });
    }

    // ---------- export ----------

    private static void export(CommandSourceStack src, String name, List<Entry> rows) {
        var server = HistoryKeeper.server();
        if (server == null) return;
        if (rows.isEmpty()) {
            server.execute(() -> src.sendFailure(Component.literal("No records found.")));
            return;
        }
        StringBuilder sb = new StringBuilder("time_utc,actor,action,detail\n");
        for (Entry e : rows) {
            sb.append(java.time.Instant.ofEpochMilli(e.ts())).append(',').append(csv(e.actor())).append(',')
                    .append(csv(e.action())).append(',').append(csv(e.detail())).append('\n');
        }
        String text = sb.toString();
        // name carries a player-typed argument; keep it a plain file name inside exports/
        String file = name.replaceAll("[^A-Za-z0-9_-]", "_") + "-" + java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".csv";
        try {
            Path dir = server.getServerDirectory().resolve("historykeeper").resolve("exports");
            Files.createDirectories(dir);
            Files.writeString(dir.resolve(file), text);
        } catch (Exception ex) {
            HistoryKeeper.LOGGER.error("[HistoryKeeper] export to {} failed", file, ex);
            server.execute(() -> src.sendFailure(Component.literal("Export failed; see the server log.")));
            return;
        }
        MutableComponent msg = Component.literal("Exported " + rows.size() + " records to historykeeper/exports/" + file)
                .withStyle(ChatFormatting.GREEN);
        if (text.getBytes(StandardCharsets.UTF_8).length <= COPY_MAX_BYTES) {
            msg.append(" ").append(Component.literal("[Copy]").withStyle(Style.EMPTY
                    .withColor(ChatFormatting.AQUA)
                    .withClickEvent(new ClickEvent(ClickEvent.Action.COPY_TO_CLIPBOARD, text))
                    .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal("Copy the CSV to your clipboard")))));
        } else {
            msg.append(Component.literal(" (too large to copy from chat, use the file)").withStyle(ChatFormatting.GRAY));
        }
        server.execute(() -> src.sendSuccess(() -> msg, false));
    }

    /**
     * One CSV field. detail holds player-typed chat and commands, and the file gets opened in a
     * spreadsheet, so a leading = + - @ is defused with an apostrophe (formula injection).
     */
    public static String csv(String s) {
        if (s == null || s.isEmpty()) return "";
        if ("=+-@".indexOf(s.charAt(0)) >= 0) s = "'" + s;
        if (s.indexOf(',') < 0 && s.indexOf('"') < 0 && s.indexOf('\n') < 0 && s.indexOf('\r') < 0) return s;
        return '"' + s.replace("\"", "\"\"") + '"';
    }

    private static MutableComponent button(String label, String command) {
        return Component.literal("[" + label + "]").withStyle(Style.EMPTY
                .withColor(ChatFormatting.GREEN)
                .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, command))
                .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal(command))));
    }

    public static String ago(long ts) {
        long s = Math.max(0, (System.currentTimeMillis() - ts) / 1000);
        if (s < 60) return s + "s ago";
        if (s < 3600) return (s / 60) + "m ago";
        if (s < 86400) return (s / 3600) + "h ago";
        return (s / 86400) + "d ago";
    }

    public static String time(long ts) {
        return java.time.Instant.ofEpochMilli(ts)
                .atZone(java.time.ZoneId.systemDefault())
                .format(java.time.format.DateTimeFormatter.ofPattern("dd-MM-yyyy HH:mm:ss"));
    }

    private static Component err(String msg) {
        return Component.literal(msg).withStyle(ChatFormatting.RED);
    }

    private Inspector() { }
}
