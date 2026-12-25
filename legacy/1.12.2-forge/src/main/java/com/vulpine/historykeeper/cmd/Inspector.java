package com.vulpine.historykeeper.cmd;

import com.vulpine.historykeeper.Config;
import com.vulpine.historykeeper.HistoryKeeper;
import com.vulpine.historykeeper.db.Database;
import com.vulpine.historykeeper.db.Dicts;
import com.vulpine.historykeeper.log.CompletableRunner;
import com.vulpine.historykeeper.log.ContainerTracker;
import com.vulpine.historykeeper.util.BlockUtil;
import com.vulpine.historykeeper.util.Msg;
import net.minecraft.block.Block;
import net.minecraft.block.BlockChest;
import net.minecraft.command.ICommandSender;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.util.text.TextFormatting;
import net.minecraft.world.World;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Inspector mode plus paginated chat output and CSV export for block and player history. */
public final class Inspector {
    private static final int PAGE_SIZE = 8;
    /** Per source table, like the on-screen limits. Bounds memory and file size on a huge history. */
    private static final int EXPORT_LIMIT = 5000;
    private static final Set<UUID> INSPECTING = ConcurrentHashMap.newKeySet();

    public static boolean isInspecting(EntityPlayerMP sp) { return INSPECTING.contains(sp.getUniqueID()); }

    static boolean toggle(EntityPlayerMP sp) {
        UUID id = sp.getUniqueID();
        if (INSPECTING.remove(id)) return false;
        INSPECTING.add(id);
        return true;
    }

    public static void clear(UUID id) { INSPECTING.remove(id); }

    private static final class Entry {
        final long ts; final String actor, action, detail;
        Entry(long ts, String actor, String action, String detail) {
            this.ts = ts; this.actor = actor; this.action = action; this.detail = detail;
        }
    }

    private interface Query { List<Entry> run() throws SQLException; }

    /** Runs a lookup off the server thread; tells the viewer when it fails. */
    private static void query(ICommandSender viewer, Query q, java.util.function.Consumer<List<Entry>> then) {
        CompletableRunner.run(() -> {
            try {
                HistoryKeeper.writer().awaitWritten(3_000); // what just happened may still be queued
                then.accept(q.run());
            } catch (SQLException e) {
                HistoryKeeper.LOGGER.error("[HistoryKeeper] lookup failed", e);
                Msg.send(viewer, "Lookup failed; see the server log.", TextFormatting.RED);
            }
        });
    }

    // ---------- block history ----------

    public static void showBlock(ICommandSender viewer, World world, BlockPos pos, int page) {
        Database db = HistoryKeeper.db();
        if (db == null) { Msg.send(viewer, "Database is not available.", TextFormatting.RED); return; }
        String dim = BlockUtil.dimKey(world);
        BlockPos other = otherHalf(world, pos);
        String at = pos.getX() + " " + pos.getY() + " " + pos.getZ();
        query(viewer, () -> blockRows(db, dim, pos, other, 200), rows -> {
            String empty = rows.isEmpty() ? whyEmpty(db, dim) : null;
            send(viewer, "Block " + at, rows, page, "/hk inspect block " + at, empty);
        });
    }

    static void exportBlock(ICommandSender viewer, World world, BlockPos pos) {
        Database db = HistoryKeeper.db();
        if (db == null) { Msg.send(viewer, "Database is not available.", TextFormatting.RED); return; }
        String dim = BlockUtil.dimKey(world);
        BlockPos other = otherHalf(world, pos);
        query(viewer, () -> blockRows(db, dim, pos, other, EXPORT_LIMIT),
                rows -> export(viewer, "block_" + pos.getX() + "_" + pos.getY() + "_" + pos.getZ(), rows));
    }

    /** The other half of a double chest, or pos itself. Container rows sit on only one of the two. */
    private static BlockPos otherHalf(World world, BlockPos pos) {
        Block block = world.getBlockState(pos).getBlock();
        if (block instanceof BlockChest) {
            for (EnumFacing f : EnumFacing.HORIZONTALS) {
                if (world.getBlockState(pos.offset(f)).getBlock() == block) return pos.offset(f);
            }
        }
        return pos;
    }

    /** An empty history does not mean nothing happened, so say what is not on record. */
    private static String whyEmpty(Database db, String dim) {
        if (!Config.get().dimensionAllowed(dim)) {
            return "No records found. Nothing is recorded in " + dim + " (dimension_blacklist).";
        }
        long oldest = db.withQuiet(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT MIN(ts) FROM " + db.t("blocks"));
                 ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }, 0L);
        return "No records found." + (oldest == 0 ? "" : " History goes back to " + time(oldest) + ".");
    }

    private static Entry containerEntry(long ts, String actor, String item, int amount) {
        return new Entry(ts, actor, amount < 0 ? "took" : "put", Math.abs(amount) + "x " + item);
    }

    /** What to show for a block row: the block that went, the one that came, or both. */
    private static String states(int action, String old, String now) {
        String was = BlockUtil.displayName(old), is = BlockUtil.displayName(now);
        if (now == null) return was;
        if (old == null || was.equals("minecraft:air") || "place".equals(Dicts.actionName(action))) return is;
        return was + " -> " + is;
    }

    /**
     * Newest first. limit applies to each source table, so up to 3x limit rows come back. Only
     * things that happened to the block: chat, commands, sessions, drops and the like are stored
     * with the player's position and belong to the player history.
     */
    private static List<Entry> blockRows(Database db, String dim, BlockPos pos, BlockPos other, int limit) throws SQLException {
        List<Entry> rows = new ArrayList<>();
        db.with(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT b.ts,a.name,b.action,os.state,ns.state,b.rolled_back FROM " + db.t("blocks") + " b" +
                    " JOIN " + db.t("actors") + " a ON a.id=b.actor_id" +
                    " LEFT JOIN " + db.t("states") + " os ON os.id=b.old_state_id" +
                    " LEFT JOIN " + db.t("states") + " ns ON ns.id=b.new_state_id" +
                    " WHERE b.dim_id=(SELECT id FROM " + db.t("dims") + " WHERE name=?)" +
                    " AND b.x=? AND b.y=? AND b.z=? ORDER BY b.ts DESC, b.id DESC LIMIT " + limit)) {
                ps.setString(1, dim); ps.setInt(2, pos.getX()); ps.setInt(3, pos.getY()); ps.setInt(4, pos.getZ());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        rows.add(new Entry(rs.getLong(1), rs.getString(2),
                                Dicts.actionName(rs.getInt(3)) + (rs.getInt(6) == 1 ? " (rolled back)" : ""),
                                states(rs.getInt(3), rs.getString(4), rs.getString(5))));
                    }
                }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT ts,actor,item,amount FROM " + db.t("container_tx") +
                    " WHERE dimension=? AND y=? AND ((x=? AND z=?) OR (x=? AND z=?))" +
                    " AND (container IS NULL OR container NOT LIKE '" + ContainerTracker.NO_BLOCK + "%')" +
                    " ORDER BY ts DESC LIMIT " + limit)) {
                bindHalves(ps, dim, pos, other);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) rows.add(containerEntry(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getInt(4)));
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
                    while (rs.next()) rows.add(new Entry(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)));
                }
            }
            return null;
        });
        rows.sort((a, b) -> Long.compare(b.ts, a.ts));
        return rows;
    }

    private static void bindHalves(PreparedStatement ps, String dim, BlockPos pos, BlockPos other) throws SQLException {
        ps.setString(1, dim);
        ps.setInt(2, pos.getY());
        ps.setInt(3, pos.getX()); ps.setInt(4, pos.getZ());
        ps.setInt(5, other.getX()); ps.setInt(6, other.getZ());
    }

    // ---------- player history ----------

    static void showPlayer(ICommandSender viewer, String target, int page) {
        Database db = HistoryKeeper.db();
        if (db == null) { Msg.send(viewer, "Database is not available.", TextFormatting.RED); return; }
        query(viewer, () -> playerRows(db, target, 300),
                rows -> send(viewer, "History of " + target, rows, page, "/hk inspect player " + target, null));
    }

    static void exportPlayer(ICommandSender viewer, String target) {
        Database db = HistoryKeeper.db();
        if (db == null) { Msg.send(viewer, "Database is not available.", TextFormatting.RED); return; }
        query(viewer, () -> playerRows(db, target, EXPORT_LIMIT), rows -> export(viewer, "player_" + target, rows));
    }

    /** Newest first. limit applies to each source table, so up to 3x limit rows come back. */
    private static List<Entry> playerRows(Database db, String target, int limit) throws SQLException {
        List<Entry> rows = new ArrayList<>();
        db.with(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT b.ts,b.action,b.x,b.y,b.z,os.state,ns.state,b.rolled_back FROM " + db.t("blocks") + " b" +
                    " LEFT JOIN " + db.t("states") + " os ON os.id=b.old_state_id" +
                    " LEFT JOIN " + db.t("states") + " ns ON ns.id=b.new_state_id" +
                    " WHERE b.actor_id=(SELECT id FROM " + db.t("actors") + " WHERE name=?)" +
                    " ORDER BY b.ts DESC, b.id DESC LIMIT " + limit)) {
                ps.setString(1, target);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        rows.add(new Entry(rs.getLong(1), target,
                                Dicts.actionName(rs.getInt(2)) + (rs.getInt(8) == 1 ? " (rolled back)" : ""),
                                states(rs.getInt(2), rs.getString(6), rs.getString(7))
                                        + " @ " + rs.getInt(3) + "," + rs.getInt(4) + "," + rs.getInt(5)));
                    }
                }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT ts,item,amount,x,y,z FROM " + db.t("container_tx") + " WHERE actor=? ORDER BY ts DESC LIMIT " + limit)) {
                ps.setString(1, target);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Entry e = containerEntry(rs.getLong(1), target, rs.getString(2), rs.getInt(3));
                        rows.add(new Entry(e.ts, e.actor, e.action,
                                e.detail + " @ " + rs.getInt(4) + "," + rs.getInt(5) + "," + rs.getInt(6)));
                    }
                }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT ts,category,detail,target FROM " + db.t("actions") + " WHERE actor=? ORDER BY ts DESC LIMIT " + limit)) {
                ps.setString(1, target);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String detail = rs.getString(3), what = rs.getString(4);
                        rows.add(new Entry(rs.getLong(1), target, rs.getString(2),
                                (what != null ? what + " " : "") + (detail == null ? "" : detail)));
                    }
                }
            }
            return null;
        });
        rows.sort((a, b) -> Long.compare(b.ts, a.ts));
        return rows;
    }

    // ---------- rendering ----------

    private static void send(ICommandSender viewer, String header, List<Entry> rows, int page, String pageCmd, String empty) {
        int pages = Math.max(1, (rows.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        int p = Math.min(Math.max(1, page), pages);
        Msg.send(viewer, Msg.text("---- ", TextFormatting.DARK_GRAY)
                .appendSibling(Msg.text(header, TextFormatting.GOLD))
                .appendSibling(Msg.text(" (page " + p + "/" + pages + ") ----", TextFormatting.DARK_GRAY)));
        if (rows.isEmpty()) {
            Msg.send(viewer, empty == null ? "No records found." : empty, TextFormatting.GRAY);
            return;
        }
        for (Entry e : rows.subList((p - 1) * PAGE_SIZE, Math.min(rows.size(), p * PAGE_SIZE))) {
            Msg.send(viewer, Msg.hover(Msg.text(ago(e.ts) + " ", TextFormatting.GRAY)
                    .appendSibling(Msg.text(e.actor, TextFormatting.AQUA))
                    .appendSibling(Msg.text(" " + e.action + " ", TextFormatting.YELLOW))
                    .appendSibling(Msg.text(e.detail == null ? "" : e.detail, TextFormatting.WHITE)), time(e.ts)));
        }
        if (!(viewer instanceof EntityPlayerMP)) return; // buttons are no use on a console
        ITextComponent nav = new TextComponentString("");
        if (p > 1) nav.appendSibling(Msg.button("<< Prev", pageCmd + " " + (p - 1))).appendText("  ");
        if (p < pages) nav.appendSibling(Msg.button("Next >>", pageCmd + " " + (p + 1))).appendText("  ");
        Msg.send(viewer, nav.appendSibling(Msg.button("Export", pageCmd + " export")));
    }

    // ---------- export ----------

    private static void export(ICommandSender viewer, String name, List<Entry> rows) {
        if (HistoryKeeper.server() == null) return;
        if (rows.isEmpty()) { Msg.send(viewer, "No records found.", TextFormatting.RED); return; }
        StringBuilder sb = new StringBuilder("time_utc,actor,action,detail\n");
        for (Entry e : rows) {
            sb.append(Instant.ofEpochMilli(e.ts)).append(',').append(csv(e.actor)).append(',')
                    .append(csv(e.action)).append(',').append(csv(e.detail)).append('\n');
        }
        // name carries a player-typed argument; keep it a plain file name inside exports/
        String file = name.replaceAll("[^A-Za-z0-9_-]", "_") + "-"
                + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".csv";
        try {
            Path dir = HistoryKeeper.server().getDataDirectory().toPath().resolve("historykeeper").resolve("exports");
            Files.createDirectories(dir);
            Files.write(dir.resolve(file), sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ex) {
            HistoryKeeper.LOGGER.error("[HistoryKeeper] export to {} failed", file, ex);
            Msg.send(viewer, "Export failed; see the server log.", TextFormatting.RED);
            return;
        }
        Msg.send(viewer, "Exported " + rows.size() + " records to historykeeper/exports/" + file, TextFormatting.GREEN);
    }

    /**
     * One CSV field. detail holds player-typed chat and commands, and the file gets opened in a
     * spreadsheet, so a leading = + - @ is defused with an apostrophe (formula injection).
     */
    static String csv(String s) {
        if (s == null || s.isEmpty()) return "";
        if ("=+-@".indexOf(s.charAt(0)) >= 0) s = "'" + s;
        if (s.indexOf(',') < 0 && s.indexOf('"') < 0 && s.indexOf('\n') < 0 && s.indexOf('\r') < 0) return s;
        return '"' + s.replace("\"", "\"\"") + '"';
    }

    static String ago(long ts) {
        long s = Math.max(0, (System.currentTimeMillis() - ts) / 1000);
        if (s < 60) return s + "s ago";
        if (s < 3600) return (s / 60) + "m ago";
        if (s < 86400) return (s / 3600) + "h ago";
        return (s / 86400) + "d ago";
    }

    static String time(long ts) {
        return Instant.ofEpochMilli(ts).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("dd-MM-yyyy HH:mm:ss"));
    }

    private Inspector() { }
}
