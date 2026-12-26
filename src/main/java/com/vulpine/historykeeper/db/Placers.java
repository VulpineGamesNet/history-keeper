package com.vulpine.historykeeper.db;

import com.vulpine.historykeeper.log.Machine;
import com.vulpine.historykeeper.util.BlockUtil;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Who placed the machine at a position. Placements since the start are remembered; older ones come
 * from the block log, which the writer threads ask, never the server thread.
 */
public final class Placers {
    /** name is null when nobody is known. */
    public record Placer(String name, String uuid, String block, long until) { }
    private record Key(String dim, int x, int y, int z) { }

    private static final int MAX = 50_000;
    private static final long UNKNOWN_MS = 5 * 60_000L;

    private static final Map<Key, Placer> KNOWN = new LinkedHashMap<>(256, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Key, Placer> e) { return size() > MAX; }
    };

    public static void remember(String dim, int x, int y, int z, String name, String uuid, String block) {
        synchronized (KNOWN) { KNOWN.put(new Key(dim, x, y, z), new Placer(name, uuid, block, Long.MAX_VALUE)); }
    }

    public static void clear() { synchronized (KNOWN) { KNOWN.clear(); } }

    /** The player who placed the machine, or null. */
    static Placer of(Database db, Connection c, Machine m) throws SQLException {
        Key key = new Key(m.dim(), m.x(), m.y(), m.z());
        Placer p;
        synchronized (KNOWN) { p = KNOWN.get(key); }
        if (p == null || p.until < System.currentTimeMillis()) {
            Placer found = find(db, c, m);
            synchronized (KNOWN) {
                Placer now = KNOWN.get(key);
                // the server thread may have seen a new placement meanwhile
                if (now != null && now != p) found = now; else KNOWN.put(key, found);
            }
            p = found;
        }
        return p.name != null && same(p.block, m.block()) ? p : null;
    }

    private static Placer find(Database db, Connection c, Machine m) throws SQLException {
        String sql = "SELECT a.name,a.uuid,s.state FROM " + db.t("blocks") + " b JOIN " + db.t("actors") + " a ON a.id=b.actor_id"
                + " JOIN " + db.t("states") + " s ON s.id=b.new_state_id"
                + " WHERE b.dim_id=(SELECT id FROM " + db.t("dims") + " WHERE name=?) AND b.x=? AND b.y=? AND b.z=?"
                + " AND b.action=" + Dicts.actionId("place") + " AND a.uuid IS NOT NULL ORDER BY b.ts DESC, b.id DESC LIMIT 1";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, m.dim());
            ps.setInt(2, m.x()); ps.setInt(3, m.y()); ps.setInt(4, m.z());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return new Placer(rs.getString(1), rs.getString(2), BlockUtil.displayName(rs.getString(3)), Long.MAX_VALUE);
            }
        }
        return new Placer(null, null, null, System.currentTimeMillis() + UNKNOWN_MS);
    }

    /**
     * The last placement there may be of something long gone, so the block has to match. A mod's
     * blocks may turn into another of the same mod, such as a nuke into its explosion.
     */
    static boolean same(String placed, String machine) {
        if (placed == null || machine.isEmpty() || placed.equals(machine)) return true;
        int i = placed.indexOf(':');
        return i > 0 && !placed.startsWith("minecraft:") && machine.startsWith(placed.substring(0, i + 1));
    }

    private Placers() { }
}
