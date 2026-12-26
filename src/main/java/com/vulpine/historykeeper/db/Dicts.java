package com.vulpine.historykeeper.db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Dictionary lookups for hk_blocks: repeated strings (actor, dimension, block state) are
 * stored once in side tables and referenced by INT id. On a server where one quarry can
 * write millions of near-identical rows, this is the difference between ~150 and ~40
 * bytes of data per row, and it shrinks the actor/dimension indexes the same way.
 *
 * Caches are shared by all writer threads and the schema migrator; entries are only ever
 * added, never evicted. The universe of values is bounded (players, dimensions, block
 * states in the registry), so the maps stay small relative to what they save.
 */
public final class Dicts {
    private final Database db;
    private final ConcurrentHashMap<String, Integer> actors = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Integer> dims = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Integer> states = new ConcurrentHashMap<>();

    Dicts(Database db) { this.db = db; }

    // ---- fixed action mapping; append only, the numbers are in the database ----

    public static final int ACTION_UNKNOWN = 0;
    private static final String[] ACTIONS = {"unknown", "break", "place", "explode", "flow", "burn", "mob", "machine"};

    public static int actionId(String action) {
        for (int i = 1; i < ACTIONS.length; i++) if (ACTIONS[i].equals(action)) return i;
        return ACTION_UNKNOWN;
    }

    public static String actionName(int id) {
        return id > 0 && id < ACTIONS.length ? ACTIONS[id] : ACTIONS[0];
    }

    // ---- id resolution, called from writer/migrator threads with a borrowed connection ----

    public int actorId(Connection c, String name, String uuid) throws SQLException {
        Integer id = actors.get(name);
        if (id != null) return id;
        id = keyed(c, db.t("actors"), name, uuid);
        actors.put(name, id);
        return id;
    }

    public int dimId(Connection c, String name) throws SQLException {
        Integer id = dims.get(name);
        if (id != null) return id;
        id = keyed(c, db.t("dims"), name, null);
        dims.put(name, id);
        return id;
    }

    /** Null in, null out - a missing state stays NULL in the row. */
    public Integer stateId(Connection c, String state) throws SQLException {
        if (state == null) return null;
        Integer id = states.get(state);
        if (id != null) return id;
        long h = state.hashCode();
        // The state column is TEXT (block states can exceed any safe unique-index prefix),
        // so dedup is: non-unique index on hash, full string compare here. A race between
        // writer threads on a brand-new state can insert a duplicate dictionary row; that
        // is harmless - both ids resolve to the same text.
        String table = db.t("states");
        id = selectStateId(c, table, h, state);
        if (id == null) {
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO " + table + " (hash,state) VALUES (?,?)", Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, h);
                ps.setString(2, state);
                ps.executeUpdate();
                try (ResultSet rs = ps.getGeneratedKeys()) {
                    if (rs.next()) id = rs.getInt(1);
                }
            }
            if (id == null) id = selectStateId(c, table, h, state);
            if (id == null) throw new SQLException("Could not resolve state dictionary id");
        }
        states.put(state, id);
        return id;
    }

    private static Integer selectStateId(Connection c, String table, long hash, String state) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT id,state FROM " + table + " WHERE hash=?")) {
            ps.setLong(1, hash);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) if (state.equals(rs.getString(2))) return rs.getInt(1);
            }
        }
        return null;
    }

    /**
     * Resolve against a name-UNIQUE table: select, insert-ignore on miss, select again.
     *
     * The second select is a locking read on MySQL. Flushes run inside a transaction and InnoDB's
     * default REPEATABLE READ pins a snapshot at the first select, so when two writer threads meet
     * a brand-new name at once the loser's INSERT IGNORE is skipped (duplicate, checked against live
     * data) while its plain re-select still reads the old snapshot: null, and the whole batch was
     * dropped ("Could not resolve dictionary id for BlackTrickster", 3 batches on 2026-09-13).
     * A locking read returns the latest committed row. Share mode, so readers never block each
     * other and nothing here can deadlock; SQLite has one writer and no such snapshot gap.
     */
    private int keyed(Connection c, String table, String name, String uuid) throws SQLException {
        Integer id = selectByName(c, table, name, false);
        if (id != null) return id;
        String ignore = db.isMysql() ? "INSERT IGNORE INTO " : "INSERT OR IGNORE INTO ";
        String sql = uuid != null
                ? ignore + table + " (name,uuid) VALUES (?,?)"
                : ignore + table + " (name) VALUES (?)";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, name);
            if (uuid != null) ps.setString(2, uuid);
            ps.executeUpdate();
        }
        id = selectByName(c, table, name, db.isMysql());
        if (id == null) throw new SQLException("Could not resolve dictionary id for " + name + " in " + table);
        return id;
    }

    private static Integer selectByName(Connection c, String table, String name, boolean latestCommitted) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT id FROM " + table + " WHERE name=?"
                + (latestCommitted ? " LOCK IN SHARE MODE" : ""))) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : null;
            }
        }
    }

    /**
     * Drop everything cached. Called when a flush transaction rolls back: dictionary rows
     * inserted inside it are gone from the database, so cached ids pointing at them would
     * silently orphan every later row that used them.
     */
    public void clearCaches() {
        actors.clear();
        dims.clear();
        states.clear();
    }
}
