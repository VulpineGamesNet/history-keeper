import com.vulpine.historykeeper.db.Database;
import com.vulpine.historykeeper.db.Schema;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Deque;
import java.util.List;

/**
 * The dictionary race that dropped whole write batches on the live MariaDB ("Could not resolve
 * dictionary id for BlackTrickster in hk_actors", 2026-09-13 and again 2026-09-18). It only exists
 * under InnoDB's REPEATABLE READ, so the SQLite checks cannot see it; this runs the real
 * Dicts.actorId against a throwaway MariaDB with a deliberately stale snapshot.
 *
 * Run after ./gradlew build, with the connector jar the server uses:
 *   docker run -d --name hk-race -e MARIADB_ALLOW_EMPTY_ROOT_PASSWORD=1 -e MARIADB_DATABASE=hk \
 *     -p 127.0.0.1:33307:3306 mariadb:10.11        # root, no password = the config defaults open() uses
 *   D="/mnt/d/MC Server Files/ATM10/mods/mysql-driver-9.1.0-all.jar"
 *   CP="build/classes/java/main:build/moddev/artifacts/neoforge-21.1.248-merged.jar:$(paste -sd: build/moddev/serverLegacyClasspath.txt):$D"
 *   javac -cp "$CP" -d /tmp/hkchk tools/DictsRaceCheck.java
 *   java  -cp "$CP:/tmp/hkchk" DictsRaceCheck
 *   docker rm -f hk-race
 * (Database's constructor names MinecraftServer, hence the Minecraft jars on the classpath.)
 * Pointed at the 1.2.1 classes instead of build/, it fails with the live error - that is the proof.
 */
public class DictsRaceCheck {

    static int checks = 0;
    static void check(boolean cond, String what) {
        checks++;
        if (!cond) throw new AssertionError("FAILED: " + what);
        System.out.println("  ok: " + what);
    }

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        var cfg = com.vulpine.historykeeper.Config.get();
        Database db = new Database(cfg, null);
        // what Database.init() would do for storage_type = "mysql", pointed at the container
        set(db, "mysql", true);
        set(db, "driver", new com.mysql.cj.jdbc.Driver());
        set(db, "url", "jdbc:mysql://127.0.0.1:33307/hk?useSSL=false&allowPublicKeyRetrieval=true");
        Method open = Database.class.getDeclaredMethod("open");
        open.setAccessible(true);
        Connection setup = (Connection) open.invoke(db);
        ((Deque<Connection>) get(db, "pool")).add(setup);
        ((List<Connection>) get(db, "all")).add(setup);
        try (Statement s = setup.createStatement()) {
            s.executeUpdate("DROP TABLE IF EXISTS hk_actors");
            s.executeUpdate("DROP TABLE IF EXISTS hk_dims");
            s.executeUpdate("DROP TABLE IF EXISTS hk_states");
            s.executeUpdate("DROP TABLE IF EXISTS hk_blocks");
        }
        Schema.create(db);
        try (Statement s = setup.createStatement(); ResultSet rs = s.executeQuery("SELECT @@tx_isolation")) {
            rs.next();
            check("REPEATABLE-READ".equals(rs.getString(1)), "server default isolation is REPEATABLE-READ, like live");
        }

        Connection a = (Connection) open.invoke(db);   // a writer thread mid-flush
        Connection b = (Connection) open.invoke(db);   // another writer thread
        a.setAutoCommit(false);
        try (Statement s = a.createStatement()) { s.executeQuery("SELECT COUNT(*) FROM hk_actors").close(); } // snapshot pinned
        try (Statement s = b.createStatement()) { s.executeUpdate("INSERT INTO hk_actors (name) VALUES ('BlackTrickster')"); }
        int winner;
        try (Statement s = b.createStatement(); ResultSet rs = s.executeQuery("SELECT id FROM hk_actors WHERE name='BlackTrickster'")) {
            rs.next();
            winner = rs.getInt(1);
        }

        // Before the fix this threw "Could not resolve dictionary id for BlackTrickster in hk_actors".
        int id = db.dicts().actorId(a, "BlackTrickster", null);
        check(id == winner, "a stale snapshot still resolves the id the other thread committed");
        check(db.dicts().actorId(a, "BlackTrickster", null) == id, "and the cache now holds it");
        int fresh = db.dicts().actorId(a, "dripstone_creeper", null);
        a.commit();
        try (Statement s = b.createStatement(); ResultSet rs = s.executeQuery("SELECT id FROM hk_actors WHERE name='dripstone_creeper'")) {
            check(rs.next() && rs.getInt(1) == fresh, "the ordinary miss-insert path still works");
        }
        check(db.dicts().dimId(a, "minecraft:overworld") == db.dicts().dimId(b, "minecraft:overworld"),
                "dims go through the same code and agree across connections");
        a.close(); b.close();
        db.close();
        System.out.println(checks + " checks passed");
    }

    private static void set(Object o, String field, Object v) throws Exception {
        Field f = o.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(o, v);
    }

    private static Object get(Object o, String field) throws Exception {
        Field f = o.getClass().getDeclaredField(field);
        f.setAccessible(true);
        return f.get(o);
    }
}
