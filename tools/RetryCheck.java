import com.vulpine.historykeeper.db.Database;
import com.vulpine.historykeeper.db.LogWriter;
import com.vulpine.historykeeper.db.Schema;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Deque;
import java.util.List;

/**
 * Failed writes are retried instead of dropped: a connection the database closed while it sat idle
 * ("Communications link failure" on the live server), and a database that restarts mid-write.
 *
 * Run after ./gradlew build, with the container and class path of DictsRaceCheck:
 *   javac -cp "$CP" -d /tmp/hkchk tools/RetryCheck.java
 *   java  -cp "$CP:/tmp/hkchk" RetryCheck hk-race      # the container name; it gets restarted
 */
public class RetryCheck {

    static int checks = 0;
    static void check(boolean cond, String what) {
        checks++;
        if (!cond) throw new AssertionError("FAILED: " + what);
        System.out.println("  ok: " + what);
    }

    static Database db;

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        db = new Database(com.vulpine.historykeeper.Config.get(), null);
        set(db, "mysql", true);
        set(db, "driver", new com.mysql.cj.jdbc.Driver());
        set(db, "url", "jdbc:mysql://127.0.0.1:33307/hk?useSSL=false&allowPublicKeyRetrieval=true");
        Method open = Database.class.getDeclaredMethod("open");
        open.setAccessible(true);
        Deque<Connection> pool = (Deque<Connection>) get(db, "pool");
        for (int i = 0; i < 2; i++) {
            Connection c = (Connection) open.invoke(db);
            pool.add(c);
            ((List<Connection>) get(db, "all")).add(c);
        }
        Schema.create(db);
        db.with(c -> { try (Statement s = c.createStatement()) { return s.executeUpdate("DELETE FROM hk_blocks"); } });

        LogWriter w = new LogWriter(db);
        set(w, "running", true);
        Method flush = LogWriter.class.getDeclaredMethod("flush", List.class);
        flush.setAccessible(true);

        flush.invoke(w, List.of(row(1)));
        check(count() == 1, "a normal batch is written");

        kill();
        flush.invoke(w, List.of(row(2), row(3)));
        check(count() == 3, "a batch survives every pooled connection being closed by the server");

        kill();
        check(count() == 3, "a read right after that works at the first try");

        new ProcessBuilder("docker", "stop", args[0]).inheritIO().start().waitFor();
        Thread restart = new Thread(() -> {
            try {
                Thread.sleep(4000);
                new ProcessBuilder("docker", "start", args[0]).inheritIO().start().waitFor();
            } catch (Exception e) { throw new RuntimeException(e); }
        });
        restart.start();
        flush.invoke(w, List.of(row(4)));
        restart.join();
        check(count() == 4, "a batch written while the database is down arrives, once");
        check(pool.size() == 2, "the outage cost no pool slots (" + pool.size() + " of 2)");
        check(((java.util.concurrent.atomic.AtomicLong) get(w, "dropped")).get() == 0, "nothing counted as dropped");
        System.out.println(checks + " checks passed");
        System.exit(0);
    }

    static int size(Connection c) throws java.sql.SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM hk_blocks")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    static int count() throws Exception { return db.with(RetryCheck::size); }

    /** Closes all pooled connections from the server's side, as an idle timeout does. */
    static void kill() throws Exception {
        try (Connection admin = new com.mysql.cj.jdbc.Driver().connect(
                "jdbc:mysql://127.0.0.1:33307/hk?user=root&useSSL=false&allowPublicKeyRetrieval=true", new java.util.Properties());
             Statement s = admin.createStatement(); Statement k = admin.createStatement();
             ResultSet rs = s.executeQuery("SELECT id FROM information_schema.processlist WHERE user='root' AND id<>CONNECTION_ID()")) {
            while (rs.next()) k.execute("KILL " + rs.getLong(1));
        }
        Thread.sleep(300);
    }

    static Object row(int n) throws Exception {
        Class<?> row = Class.forName("com.vulpine.historykeeper.db.LogWriter$Row");
        Class<?> kind = Class.forName("com.vulpine.historykeeper.db.LogWriter$Kind");
        Object block = null;
        for (Object k : kind.getEnumConstants()) if (k.toString().equals("BLOCK")) block = k;
        var ctor = row.getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        return ctor.newInstance(block, new Object[]{System.currentTimeMillis(), "Tester" + n, "uuid" + n,
                "minecraft:overworld", n, 2, 3, 0, 0, "break", "{Name:\"minecraft:stone\"}", null, null});
    }

    static Object get(Object o, String f) throws Exception {
        Field x = o.getClass().getDeclaredField(f);
        x.setAccessible(true);
        return x.get(o);
    }

    static void set(Object o, String f, Object v) throws Exception {
        Field x = o.getClass().getDeclaredField(f);
        x.setAccessible(true);
        x.set(o, v);
    }
}
