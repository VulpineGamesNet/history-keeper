import com.vulpine.historykeeper.db.Database;
import com.vulpine.historykeeper.db.LogWriter;
import com.vulpine.historykeeper.db.Schema;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Deque;
import java.util.List;

/**
 * Exercises the real LogWriter.flush() BLOCK path against a real SQLite database:
 * dictionary id resolution, TINYINT action mapping, and the 12-column parameter
 * binding. Reflection stands in for the MinecraftServer the Database normally
 * needs, nothing else is faked.
 *
 * Run after ./gradlew build (sqlite-jdbc path from the gradle cache):
 *   javac -cp build/classes/java/main -d /tmp/hkchk tools/WriterCheck.java
 *   java  -cp build/classes/java/main:/tmp/hkchk:<sqlite-jdbc.jar>:<slf4j.jar> WriterCheck
 */
public class WriterCheck {

    static int checks = 0;
    static void check(boolean cond, String what) {
        checks++;
        if (!cond) throw new AssertionError("FAILED: " + what);
        System.out.println("  ok: " + what);
    }

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        Path dbFile = Files.createTempFile("hkwriter", ".db");
        Files.delete(dbFile);

        var cfg = com.vulpine.historykeeper.Config.get();
        Database db = new Database(cfg, null);

        // what Database.init() would do, minus the MinecraftServer it needs for the path
        set(db, "driver", new org.sqlite.JDBC());
        set(db, "url", "jdbc:sqlite:" + dbFile.toAbsolutePath());
        Method open = Database.class.getDeclaredMethod("open");
        open.setAccessible(true);
        Connection c = (Connection) open.invoke(db);
        ((Deque<Connection>) get(db, "pool")).add(c);
        ((List<Connection>) get(db, "all")).add(c);
        Schema.create(db);

        LogWriter w = new LogWriter(db);
        long ts = System.currentTimeMillis();
        Object rowBreak = row(ts, "Tester", "uuid-t", "minecraft:overworld", 1, 2, 3,
                "break", "{Name:\"minecraft:stone\"}", null, new byte[]{1, 2});
        Object rowPlace = row(ts + 1, "Tester", "uuid-t", "minecraft:overworld", 4, 5, 6,
                "place", "{Name:\"minecraft:stone\"}", "{Name:\"minecraft:dirt\"}", null);
        Method flush = LogWriter.class.getDeclaredMethod("flush", List.class);
        flush.setAccessible(true);
        flush.invoke(w, List.of(rowBreak, rowPlace));

        try (Statement s = c.createStatement()) {
            ResultSet rs = s.executeQuery(
                "SELECT b.ts,a.name,a.uuid,d.name,b.x,b.y,b.z,b.chunk_x,b.chunk_z,b.action," +
                "os.state,ns.state,b.old_nbt FROM hk_blocks b" +
                " JOIN hk_actors a ON a.id=b.actor_id" +
                " JOIN hk_dims d ON d.id=b.dim_id" +
                " LEFT JOIN hk_states os ON os.id=b.old_state_id" +
                " LEFT JOIN hk_states ns ON ns.id=b.new_state_id ORDER BY b.ts");
            check(rs.next(), "break row written");
            check(rs.getLong(1) == ts, "ts bound to the right column");
            check("Tester".equals(rs.getString(2)), "actor resolved through hk_actors");
            check("uuid-t".equals(rs.getString(3)), "actor uuid stored in the dictionary");
            check("minecraft:overworld".equals(rs.getString(4)), "dimension resolved through hk_dims");
            check(rs.getInt(5) == 1 && rs.getInt(6) == 2 && rs.getInt(7) == 3, "x/y/z in order");
            check(rs.getInt(8) == 0 && rs.getInt(9) == 0, "chunk coords in order");
            check(rs.getInt(10) == 1, "action 'break' mapped to 1");
            check("{Name:\"minecraft:stone\"}".equals(rs.getString(11)), "old state resolved through hk_states");
            check(rs.getString(12) == null, "null new state stays NULL");
            check(rs.getBytes(13).length == 2, "old_nbt blob survives");
            check(rs.next(), "place row written");
            check(rs.getInt(10) == 2, "action 'place' mapped to 2");
            check("{Name:\"minecraft:dirt\"}".equals(rs.getString(12)), "place new state resolved");

            rs = s.executeQuery("SELECT COUNT(*) FROM hk_states");
            rs.next();
            check(rs.getInt(1) == 2, "shared state string deduplicated in the dictionary");
            rs = s.executeQuery("SELECT COUNT(*) FROM hk_actors");
            rs.next();
            check(rs.getInt(1) == 1, "actor stored once across rows");
        }

        check(w.writtenCount() == 2, "written counter matches");
        db.close();
        Files.deleteIfExists(dbFile);
        System.out.println("\nALL " + checks + " CHECKS PASSED");
    }

    private static Object row(long ts, String actor, String uuid, String dim, int x, int y, int z,
                              String action, String oldState, String newState, byte[] nbt) {
        return new LogWriter.Row(LogWriter.Kind.BLOCK, new Object[]{
                ts, actor, uuid, dim, x, y, z, x >> 4, z >> 4, action, oldState, newState, nbt});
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
