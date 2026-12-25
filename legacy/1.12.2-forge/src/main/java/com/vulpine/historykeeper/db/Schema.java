package com.vulpine.historykeeper.db;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;

/** Creates all tables and indexes. Idempotent. */
public final class Schema {

    public static void create(Database db) throws SQLException {
        boolean my = db.isMysql();
        String pk = my ? "BIGINT AUTO_INCREMENT PRIMARY KEY" : "INTEGER PRIMARY KEY AUTOINCREMENT";
        // dictionary ids are referenced as INT columns, so their PK is INT, not BIGINT
        String dictPk = my ? "INT AUTO_INCREMENT PRIMARY KEY" : "INTEGER PRIMARY KEY AUTOINCREMENT";
        String text = my ? "TEXT" : "TEXT";
        // MySQL's default collation is already case-insensitive; SQLite needs COLLATE NOCASE
        // so that `actor = ?` stays index-backed instead of needing LOWER(actor).
        String str = my ? "VARCHAR(191)" : "TEXT COLLATE NOCASE";
        String blob = my ? "LONGBLOB" : "BLOB";
        String engine = my ? " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4" : "";
        // MariaDB-only: transparent page compression on the high-volume row tables. The
        // dictionary schema makes rows repetitive by design, which is exactly what page
        // compression eats. MySQL uses a different, filesystem-dependent mechanism, so it
        // is skipped there rather than risking a failed CREATE at boot.
        String compressed = engine + (db.isMariadb() ? " PAGE_COMPRESSED=1" : "");

        List<String> ddl = Arrays.asList(
            // players (uuid <-> name mapping)
            "CREATE TABLE IF NOT EXISTS " + db.t("players") + " (" +
                "uuid " + str + " NOT NULL PRIMARY KEY," +
                "name " + str + " NOT NULL," +
                "first_seen BIGINT NOT NULL," +
                "last_seen BIGINT NOT NULL" +
            ")" + engine,

            // dictionaries: repeated strings stored once, referenced by INT id from hk_blocks
            "CREATE TABLE IF NOT EXISTS " + db.t("actors") + " (" +
                "id " + dictPk + "," +
                "name " + str + " NOT NULL UNIQUE," +
                "uuid " + str +
            ")" + engine,

            "CREATE TABLE IF NOT EXISTS " + db.t("dims") + " (" +
                "id " + dictPk + "," +
                "name " + str + " NOT NULL UNIQUE" +
            ")" + engine,

            // state is TEXT (serialized block states can be long), deduped via the hash
            // index plus a full compare in Dicts, not via a unique constraint
            "CREATE TABLE IF NOT EXISTS " + db.t("states") + " (" +
                "id " + dictPk + "," +
                "hash BIGINT NOT NULL," +
                "state " + text + " NOT NULL" +
            ")" + engine,

            // generic action log (blocks, interactions, items, chat, commands, ...)
            "CREATE TABLE IF NOT EXISTS " + db.t("actions") + " (" +
                "id " + pk + "," +
                "ts BIGINT NOT NULL," +
                "category " + str + " NOT NULL," +
                "actor " + str + " NOT NULL," +
                "actor_uuid " + str + "," +
                "dimension " + str + "," +
                "x INT, y INT, z INT," +
                "target " + text + "," +
                "detail " + text + "," +
                "rolled_back TINYINT NOT NULL DEFAULT 0" +
            ")" + compressed,

            // block changes with enough state to roll back; strings live in the dictionaries
            "CREATE TABLE IF NOT EXISTS " + db.t("blocks") + " (" +
                "id " + pk + "," +
                "ts BIGINT NOT NULL," +
                "actor_id INT NOT NULL," +             // -> hk_actors
                "dim_id INT NOT NULL," +               // -> hk_dims
                "x INT NOT NULL, y INT NOT NULL, z INT NOT NULL," +
                "chunk_x INT NOT NULL, chunk_z INT NOT NULL," +
                "action TINYINT NOT NULL," +           // Dicts.actionId: break | place | explode | flow | burn | mob
                "old_state_id INT," +                  // -> hk_states, NULL = none
                "new_state_id INT," +
                "old_nbt " + blob + "," +               // block entity NBT if any
                "rolled_back TINYINT NOT NULL DEFAULT 0" +
            ")" + compressed,

            // container transactions (item taken/put)
            "CREATE TABLE IF NOT EXISTS " + db.t("container_tx") + " (" +
                "id " + pk + "," +
                "ts BIGINT NOT NULL," +
                "actor " + str + " NOT NULL," +
                "actor_uuid " + str + "," +
                "dimension " + str + "," +
                "x INT, y INT, z INT," +
                "item " + str + " NOT NULL," +
                "amount INT NOT NULL," +               // positive = added, negative = removed
                "container " + str + "," +
                "rolled_back TINYINT NOT NULL DEFAULT 0" +
            ")" + compressed,

            // full inventory / enderchest snapshots
            "CREATE TABLE IF NOT EXISTS " + db.t("inv_backups") + " (" +
                "id " + pk + "," +
                "ts BIGINT NOT NULL," +
                "player_uuid " + str + " NOT NULL," +
                "player_name " + str + " NOT NULL," +
                "kind " + str + " NOT NULL," +          // inventory | enderchest
                "reason " + str + "," +                 // periodic | death | logout | manual | pre_rollback
                "data " + blob + " NOT NULL" +           // gzipped NBT
            ")" + engine,

            // chunk snapshots
            "CREATE TABLE IF NOT EXISTS " + db.t("chunk_backups") + " (" +
                "id " + pk + "," +
                "ts BIGINT NOT NULL," +
                "dimension " + str + " NOT NULL," +
                "chunk_x INT NOT NULL," +
                "chunk_z INT NOT NULL," +
                "reason " + str + "," +
                "data " + blob + " NOT NULL" +
            ")" + engine,

            // rollback operations, so /hk undo can revert them
            "CREATE TABLE IF NOT EXISTS " + db.t("rollbacks") + " (" +
                "id " + pk + "," +
                "ts BIGINT NOT NULL," +
                "operator " + str + " NOT NULL," +
                "kind " + str + " NOT NULL," +          // chunk | player | area
                "params " + text + "," +
                "affected INT NOT NULL DEFAULT 0," +
                "undo_data " + blob + "," +
                "undone TINYINT NOT NULL DEFAULT 0" +
            ")" + engine
        );

        List<String> idx = Arrays.asList(
            "CREATE INDEX IF NOT EXISTS idx_act_ts ON " + db.t("actions") + " (ts)",
            "CREATE INDEX IF NOT EXISTS idx_act_actor ON " + db.t("actions") + " (actor, ts)",
            "CREATE INDEX IF NOT EXISTS idx_act_cat ON " + db.t("actions") + " (category, ts)",
            "CREATE INDEX IF NOT EXISTS idx_act_pos ON " + db.t("actions") + " (dimension, x, y, z)",
            "CREATE INDEX IF NOT EXISTS idx_blk_pos ON " + db.t("blocks") + " (dim_id, x, y, z, ts)",
            "CREATE INDEX IF NOT EXISTS idx_blk_chunk ON " + db.t("blocks") + " (dim_id, chunk_x, chunk_z, ts)",
            "CREATE INDEX IF NOT EXISTS idx_blk_actor ON " + db.t("blocks") + " (actor_id, ts)",
            // purge deletes by age, so every purged table needs a ts index
            "CREATE INDEX IF NOT EXISTS idx_blk_ts ON " + db.t("blocks") + " (ts)",
            "CREATE INDEX IF NOT EXISTS idx_states_hash ON " + db.t("states") + " (hash)",
            "CREATE INDEX IF NOT EXISTS idx_ctx_ts ON " + db.t("container_tx") + " (ts)",
            "CREATE INDEX IF NOT EXISTS idx_chk_ts ON " + db.t("chunk_backups") + " (ts)",
            "CREATE INDEX IF NOT EXISTS idx_rb_ts ON " + db.t("rollbacks") + " (ts)",
            "CREATE INDEX IF NOT EXISTS idx_inv_ts ON " + db.t("inv_backups") + " (ts)",
            "CREATE INDEX IF NOT EXISTS idx_ctx_pos ON " + db.t("container_tx") + " (dimension, x, y, z, ts)",
            "CREATE INDEX IF NOT EXISTS idx_ctx_actor ON " + db.t("container_tx") + " (actor, ts)",
            "CREATE INDEX IF NOT EXISTS idx_inv_player ON " + db.t("inv_backups") + " (player_uuid, kind, ts)",
            "CREATE INDEX IF NOT EXISTS idx_chk ON " + db.t("chunk_backups") + " (dimension, chunk_x, chunk_z, ts)",
            "CREATE INDEX IF NOT EXISTS idx_players_name ON " + db.t("players") + " (name)"
        );

        Connection c = db.borrow();
        try (Statement s = c.createStatement()) {
            for (String sql : ddl) s.execute(sql);
            for (String sql : idx) {
                try { s.execute(sql); } catch (SQLException e) { /* MySQL < 8 lacks IF NOT EXISTS on index */ }
            }
        } finally {
            db.release(c);
        }
    }

    private Schema() { }
}
