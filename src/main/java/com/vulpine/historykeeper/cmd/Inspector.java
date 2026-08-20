package com.vulpine.historykeeper.cmd;

import com.vulpine.historykeeper.HistoryKeeper;
import com.vulpine.historykeeper.db.Database;
import com.vulpine.historykeeper.log.CompletableRunner;
import com.vulpine.historykeeper.util.BlockUtil;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Inspector mode plus paginated chat output for block and player history. */
public final class Inspector {
    public static final int PAGE_SIZE = 8;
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

        CompletableRunner.run(() -> {
            List<Entry> rows = new ArrayList<>();
            db.withQuiet(c -> {
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT ts,actor,action,old_state,new_state,rolled_back FROM " + db.t("blocks") +
                        " WHERE dimension=? AND x=? AND y=? AND z=? ORDER BY ts DESC LIMIT 200")) {
                    ps.setString(1, dim); ps.setInt(2, x); ps.setInt(3, y); ps.setInt(4, z);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            String act = rs.getString(3);
                            String which = "place".equals(act) ? rs.getString(5) : rs.getString(4);
                            rows.add(new Entry(rs.getLong(1), rs.getString(2),
                                    act + (rs.getInt(6) == 1 ? " (rolled back)" : ""),
                                    BlockUtil.displayName(which)));
                        }
                    }
                }
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT ts,actor,item,amount FROM " + db.t("container_tx") +
                        " WHERE dimension=? AND x=? AND y=? AND z=? ORDER BY ts DESC LIMIT 200")) {
                    ps.setString(1, dim); ps.setInt(2, x); ps.setInt(3, y); ps.setInt(4, z);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            int amt = rs.getInt(4);
                            rows.add(new Entry(rs.getLong(1), rs.getString(2),
                                    amt < 0 ? "took" : "put", Math.abs(amt) + "x " + rs.getString(3)));
                        }
                    }
                }
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT ts,actor,category,detail FROM " + db.t("actions") +
                        " WHERE dimension=? AND x=? AND y=? AND z=? ORDER BY ts DESC LIMIT 200")) {
                    ps.setString(1, dim); ps.setInt(2, x); ps.setInt(3, y); ps.setInt(4, z);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            rows.add(new Entry(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)));
                        }
                    }
                }
                return null;
            }, null);

            rows.sort((a, b) -> Long.compare(b.ts(), a.ts()));
            String header = "Block " + x + ", " + y + ", " + z;
            String cmd = "/hk inspect block " + x + " " + y + " " + z;
            send(viewer, header, rows, page, cmd);
        });
    }

    // ---------- player history ----------

    public static void showPlayer(ServerPlayer viewer, String targetName, int page) {
        Database db = HistoryKeeper.db();
        if (db == null) { viewer.sendSystemMessage(err("Database is not available.")); return; }

        CompletableRunner.run(() -> {
            List<Entry> rows = new ArrayList<>();
            db.withQuiet(c -> {
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT ts,action,dimension,x,y,z,old_state,new_state FROM " + db.t("blocks") +
                        " WHERE LOWER(actor)=? ORDER BY ts DESC LIMIT 300")) {
                    ps.setString(1, targetName.toLowerCase(java.util.Locale.ROOT));
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            String act = rs.getString(2);
                            String which = "place".equals(act) ? rs.getString(8) : rs.getString(7);
                            rows.add(new Entry(rs.getLong(1), targetName, act,
                                    BlockUtil.displayName(which) + " @ " + rs.getInt(4) + "," + rs.getInt(5) + "," + rs.getInt(6)));
                        }
                    }
                }
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT ts,category,detail,target,x,y,z FROM " + db.t("actions") +
                        " WHERE LOWER(actor)=? ORDER BY ts DESC LIMIT 300")) {
                    ps.setString(1, targetName.toLowerCase(java.util.Locale.ROOT));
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
            send(viewer, "History of " + targetName, rows, page, "/hk inspect player " + targetName);
        });
    }

    // ---------- rendering ----------

    private static void send(ServerPlayer viewer, String header, List<Entry> rows, int page, String pageCmd) {
        var server = HistoryKeeper.server();
        if (server == null) return;
        server.execute(() -> {
            int pages = Math.max(1, (rows.size() + PAGE_SIZE - 1) / PAGE_SIZE);
            int p = Math.min(Math.max(1, page), pages);
            viewer.sendSystemMessage(Component.literal("---- ").withStyle(ChatFormatting.DARK_GRAY)
                    .append(Component.literal(header).withStyle(ChatFormatting.GOLD))
                    .append(Component.literal(" (page " + p + "/" + pages + ") ----").withStyle(ChatFormatting.DARK_GRAY)));
            if (rows.isEmpty()) {
                viewer.sendSystemMessage(Component.literal("No records found.").withStyle(ChatFormatting.GRAY));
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
            if (p > 1) nav.append(button("<< Prev", pageCmd + " " + (p - 1)));
            if (p > 1 && p < pages) nav.append(Component.literal("  "));
            if (p < pages) nav.append(button("Next >>", pageCmd + " " + (p + 1)));
            if (pages > 1) viewer.sendSystemMessage(nav);
        });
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
