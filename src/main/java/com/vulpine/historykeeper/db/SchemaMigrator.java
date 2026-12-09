package com.vulpine.historykeeper.db;

import com.vulpine.historykeeper.Config;
import com.vulpine.historykeeper.HistoryKeeper;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One-way migration of a pre-1.2.0 hk_blocks table (inline strings) into the dictionary
 * schema. Runs entirely in the background: the old table is renamed at boot - a metadata-only
 * operation - the new table is created empty, and logging continues uninterrupted while rows
 * are copied over newest-first in bounded slices. Each slice is copied and deleted in one
 * transaction, so a crash mid-migration resumes cleanly at the next boot.
 *
 * Until a row has been migrated it is invisible to /hk inspect and rollback; migrating
 * newest-first keeps the recent history - what investigations actually use - available
 * within minutes. Rows older than purge_days and rows matching the actor/dimension
 * blacklists are dropped instead of copied: purge would delete the former on its next
 * cycle anyway, and the latter are exactly what the blacklists exist to exclude.
 */
public final class SchemaMigrator {
    private static final int SLICE = 10_000;
    private static final long SLEEP_MS = 50;

    private static final AtomicLong remaining = new AtomicLong(-1);

    /** Human line for /hk status, or null when no migration is running. */
    public static String status() {
        long r = remaining.get();
        return r < 0 ? null : "Schema migration: ~" + r + " legacy rows left";
    }

    /**
     * Called before Schema.create. Renames a legacy blocks table out of the way so the
     * dictionary-schema table can be created under the real name. Returns true when a
     * legacy table (fresh or from an interrupted run) is waiting to be migrated.
     */
    public static boolean prepare(Database db) throws SQLException {
        return db.with(c -> {
            if (tableExists(c, db.t("blocks_legacy"))) return true;
            if (!tableExists(c, db.t("blocks")) || !hasColumn(c, db.t("blocks"), "actor")) return false;
            try (Statement s = c.createStatement()) {
                s.execute("ALTER TABLE " + db.t("blocks") + " RENAME TO " + db.t("blocks_legacy"));
                if (!db.isMysql()) {
                    // SQLite index names are database-global and follow the renamed table,
                    // so Schema.create's CREATE INDEX IF NOT EXISTS would silently skip
                    // creating them on the NEW table. The migrator only reads legacy rows
                    // by primary key, so the old indexes are dead weight - drop them.
                    for (String idx : new String[]{"idx_blk_pos", "idx_blk_chunk", "idx_blk_actor", "idx_blk_ts"}) {
                        s.execute("DROP INDEX IF EXISTS " + idx);
                    }
                }
            }
            HistoryKeeper.LOGGER.info("[HistoryKeeper] legacy hk_blocks detected, renamed for background migration");
            return true;
        });
    }

    /** Called after Schema.create. No-op unless prepare() found a legacy table. */
    public static void startIfNeeded(Database db, boolean legacyPresent) {
        if (!legacyPresent) return;
        Thread t = new Thread(() -> run(db), "HistoryKeeper-Migrator");
        t.setDaemon(true);
        t.start();
    }

    private static void run(Database db) {
        String legacy = db.t("blocks_legacy");
        try {
            long total = db.with(c -> {
                try (Statement s = c.createStatement();
                     ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM " + legacy)) {
                    return rs.next() ? rs.getLong(1) : 0L;
                }
            });
            remaining.set(total);
            HistoryKeeper.LOGGER.info("[HistoryKeeper] migrating {} legacy block rows in the background", total);

            long migrated = 0, skipped = 0;
            while (true) {
                int[] res = migrateSlice(db, legacy); // {read, inserted}
                if (res == null) break; // legacy table empty and dropped
                migrated += res[1];
                skipped += res[0] - res[1];
                if (remaining.addAndGet(-res[0]) < 0) remaining.set(0);
                Thread.sleep(SLEEP_MS);
            }
            remaining.set(-1);
            HistoryKeeper.LOGGER.info("[HistoryKeeper] legacy block migration done: {} rows migrated, {} dropped (blacklisted or older than purge_days)",
                    migrated, skipped);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            remaining.set(-1);
        } catch (Exception e) {
            // resumes at next boot - prepare() sees the leftover legacy table
            remaining.set(-1);
            HistoryKeeper.LOGGER.error("[HistoryKeeper] legacy block migration stopped, will resume next boot", e);
        }
    }

    /** @return {rows read, rows inserted}, or null when the legacy table was empty and has been dropped. */
    private static int[] migrateSlice(Database db, String legacy) throws SQLException {
        Connection c = db.borrow();
        try {
            long minId = Long.MAX_VALUE;
            int read = 0, inserted = 0;
            Config cfg = Config.get();
            long cutoff = cfg.purgeDays <= 0 ? Long.MIN_VALUE
                    : System.currentTimeMillis() - cfg.purgeDays * 86_400_000L;

            c.setAutoCommit(false);
            try (PreparedStatement sel = c.prepareStatement(
                        "SELECT id,ts,actor,actor_uuid,dimension,x,y,z,chunk_x,chunk_z,action," +
                        "old_state,new_state,old_nbt,rolled_back FROM " + legacy +
                        " ORDER BY id DESC LIMIT " + SLICE);
                 PreparedStatement ins = c.prepareStatement(
                        "INSERT INTO " + db.t("blocks") +
                        " (ts,actor_id,dim_id,x,y,z,chunk_x,chunk_z,action,old_state_id,new_state_id,old_nbt,rolled_back)" +
                        " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                sel.setFetchSize(1024);
                try (ResultSet rs = sel.executeQuery()) {
                    while (rs.next()) {
                        read++;
                        minId = Math.min(minId, rs.getLong(1));
                        long ts = rs.getLong(2);
                        String actor = rs.getString(3);
                        String dim = rs.getString(5);
                        if (ts < cutoff || !cfg.actorAllowed(actor) || !cfg.dimensionAllowed(dim)) continue;
                        ins.setLong(1, ts);
                        ins.setInt(2, db.dicts().actorId(c, actor, rs.getString(4)));
                        ins.setInt(3, db.dicts().dimId(c, dim));
                        ins.setInt(4, rs.getInt(6));
                        ins.setInt(5, rs.getInt(7));
                        ins.setInt(6, rs.getInt(8));
                        ins.setInt(7, rs.getInt(9));
                        ins.setInt(8, rs.getInt(10));
                        ins.setInt(9, Dicts.actionId(rs.getString(11)));
                        ins.setObject(10, db.dicts().stateId(c, rs.getString(12)));
                        ins.setObject(11, db.dicts().stateId(c, rs.getString(13)));
                        ins.setBytes(12, rs.getBytes(14));
                        ins.setInt(13, rs.getInt(15));
                        ins.addBatch();
                        inserted++;
                    }
                }
                if (read == 0) {
                    c.commit();
                    c.setAutoCommit(true);
                    try (Statement s = c.createStatement()) {
                        s.execute("DROP TABLE " + legacy);
                    }
                    return null;
                }
                if (inserted > 0) ins.executeBatch();
                // the slice is the topmost ids, so one range delete removes exactly it
                try (PreparedStatement del = c.prepareStatement("DELETE FROM " + legacy + " WHERE id>=?")) {
                    del.setLong(1, minId);
                    del.executeUpdate();
                }
                c.commit();
                return new int[]{read, inserted};
            } catch (SQLException e) {
                try { c.rollback(); } catch (SQLException ignored) { }
                db.dicts().clearCaches();
                throw e;
            } finally {
                try { c.setAutoCommit(true); } catch (SQLException ignored) { }
            }
        } finally {
            db.release(c);
        }
    }

    private static boolean tableExists(Connection c, String table) throws SQLException {
        try (ResultSet rs = c.getMetaData().getTables(c.getCatalog(), null, table, null)) {
            return rs.next();
        }
    }

    private static boolean hasColumn(Connection c, String table, String column) throws SQLException {
        try (ResultSet rs = c.getMetaData().getColumns(c.getCatalog(), null, table, column)) {
            return rs.next();
        }
    }

    private SchemaMigrator() { }
}
