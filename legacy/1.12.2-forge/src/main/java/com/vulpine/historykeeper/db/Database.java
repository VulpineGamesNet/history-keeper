package com.vulpine.historykeeper.db;

import com.vulpine.historykeeper.Config;
import com.vulpine.historykeeper.HistoryKeeper;
import net.minecraft.server.MinecraftServer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.*;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Tiny dependency-free connection pool over JDBC supporting SQLite and MySQL/MariaDB.
 */
public class Database implements AutoCloseable {
    private final Config config;
    private final MinecraftServer server;
    private final Deque<Connection> pool = new ArrayDeque<>();
    private final List<Connection> all = new ArrayList<>();
    private final boolean mysql;
    private final Dicts dicts = new Dicts(this);
    private boolean mariadb;
    private String url;
    private java.sql.Driver driver;
    private volatile boolean closed = false;

    public Database(Config config, MinecraftServer server) {
        this.config = config;
        this.server = server;
        this.mysql = "mysql".equalsIgnoreCase(config.storageType) || "mariadb".equalsIgnoreCase(config.storageType);
    }

    public boolean isMysql() { return mysql; }
    /** True when the mysql-type server actually is MariaDB - gates MariaDB-only DDL. */
    public boolean isMariadb() { return mariadb; }
    public Dicts dicts() { return dicts; }
    public String prefix() { return config.tablePrefix; }
    public String t(String name) { return config.tablePrefix + name; }

    public void init() throws Exception {
        if (mysql) {
            // Bundled in the mod jar and relocated there; it talks to MySQL as well.
            driver = new org.mariadb.jdbc.Driver();
            url = "jdbc:mariadb://" + config.host + ":" + config.port + "/" + config.databaseName
                    + "?sslMode=disable&allowPublicKeyRetrieval=true&useBulkStmts=true";
        } else {
            driver = new org.sqlite.JDBC();
            Path dir = server.getDataDirectory().toPath().resolve("historykeeper");
            Files.createDirectories(dir);
            url = "jdbc:sqlite:" + dir.resolve("history.db").toAbsolutePath();
        }
        int size = mysql ? Math.max(2, config.poolSize) : Math.max(2, Math.min(4, config.poolSize));
        for (int i = 0; i < size; i++) {
            Connection c = open();
            all.add(c);
            pool.add(c);
        }
        if (mysql) {
            mariadb = with(c -> {
                try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT VERSION()")) {
                    return rs.next() && rs.getString(1).toLowerCase().contains("mariadb");
                }
            });
        }
        Schema.create(this);
    }

    private Connection open() throws SQLException {
        if (driver == null) throw new SQLException("Database not initialised");
        // Connect through the Driver instance rather than DriverManager, which cannot see
        // drivers loaded by the mod class loader ("No suitable driver").
        java.util.Properties props = new java.util.Properties();
        if (mysql) {
            props.setProperty("user", config.user);
            if (config.password != null) props.setProperty("password", config.password);
        }
        Connection c = driver.connect(url, props);
        if (c == null) throw new SQLException("JDBC driver rejected the url: " + url);
        c.setAutoCommit(true);
        if (!mysql) {
            try (Statement s = c.createStatement()) {
                s.execute("PRAGMA journal_mode=WAL");
                s.execute("PRAGMA synchronous=NORMAL");
                s.execute("PRAGMA busy_timeout=15000");
                s.execute("PRAGMA foreign_keys=ON");
                // Tuning for multi-GB databases: bigger pages and cache mean fewer
                // reads per index lookup, and a WAL cap stops it growing without bound.
                s.execute("PRAGMA cache_size=-16384");           // 16 MB page cache per connection
                s.execute("PRAGMA mmap_size=268435456");         // 256 MB memory map
                s.execute("PRAGMA temp_store=MEMORY");
                s.execute("PRAGMA wal_autocheckpoint=4000");     // ~16 MB WAL
            }
        }
        return c;
    }

    /** Borrow a connection; must be returned via {@link #release(Connection)}. */
    public Connection borrow() throws SQLException {
        synchronized (pool) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (pool.isEmpty()) {
                if (closed) throw new SQLException("Database closed");
                long waitMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (waitMs <= 0) throw new SQLException("Timed out waiting for a DB connection");
                try { pool.wait(waitMs); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new SQLException("Interrupted");
                }
            }
            Connection c = pool.poll();
            // MySQL closes idle connections on its side; only a ping shows it
            if (c != null && mysql && !c.isValid(2)) {
                try { c.close(); } catch (SQLException ignored) { }
                all.remove(c);
            }
            if (c == null || c.isClosed()) {
                try {
                    c = open();
                } catch (SQLException e) {
                    // keep the slot, or an outage would shrink the pool until nothing is left
                    if (c != null) pool.add(c);
                    pool.notify();
                    throw e;
                }
                all.add(c);
            }
            return c;
        }
    }

    public void release(Connection c) {
        if (c == null) return;
        synchronized (pool) {
            pool.add(c);
            pool.notifyAll();
        }
    }

    /**
     * Closes a connection the server has dropped, so that {@link #borrow()} replaces it. Without
     * this it goes back to the pool looking open and fails whoever borrows it next.
     */
    void discardIfDead(Connection c) {
        if (c == null) return;
        try {
            if (c.isValid(2)) return;
        } catch (SQLException ignored) { }
        try { c.close(); } catch (SQLException ignored) { }
        synchronized (pool) { all.remove(c); }
    }

    public interface SqlWork<T> { T run(Connection c) throws SQLException; }

    public <T> T with(SqlWork<T> work) throws SQLException {
        Connection c = borrow();
        try {
            return work.run(c);
        } catch (SQLException e) {
            discardIfDead(c);
            throw e;
        } finally {
            release(c);
        }
    }

    /** Same as {@link #with} but logs and swallows errors, returning a fallback. */
    public <T> T withQuiet(SqlWork<T> work, T fallback) {
        try {
            return with(work);
        } catch (SQLException e) {
            HistoryKeeper.LOGGER.error("[HistoryKeeper] SQL error", e);
            return fallback;
        }
    }

    public void execute(String sql) throws SQLException {
        with(c -> {
            try (Statement s = c.createStatement()) { s.execute(sql); }
            return null;
        });
    }

    /**
     * Reclaims space left behind by deletes. SQLite never shrinks its file on its own,
     * so this is what actually returns disk space after a purge. MySQL uses OPTIMIZE TABLE.
     */
    public boolean vacuum() {
        try {
            if (mysql) {
                for (String table : new String[]{"actions", "blocks", "container_tx",
                                                 "chunk_backups", "rollbacks", "inv_backups"}) {
                    execute("OPTIMIZE TABLE " + t(table));
                }
            } else {
                // VACUUM cannot run inside a transaction and needs exclusive access.
                Connection c = borrow();
                try (Statement s = c.createStatement()) {
                    s.execute("VACUUM");
                } finally {
                    release(c);
                }
            }
            return true;
        } catch (SQLException e) {
            HistoryKeeper.LOGGER.error("[HistoryKeeper] vacuum failed", e);
            return false;
        }
    }

    /** Size of the SQLite file in bytes, or 0 when unknown (for example on MySQL). */
    public long sizeOnDisk() {
        if (mysql || url == null) return 0L;
        try {
            Path file = Paths.get(url.substring("jdbc:sqlite:".length()));
            return Files.exists(file) ? Files.size(file) : 0L;
        } catch (Exception e) {
            return 0L;
        }
    }

    @Override
    public void close() {
        closed = true;
        synchronized (pool) {
            for (Connection c : all) {
                try { c.close(); } catch (SQLException ignored) { }
            }
            all.clear();
            pool.clear();
            pool.notifyAll();
        }
    }
}
