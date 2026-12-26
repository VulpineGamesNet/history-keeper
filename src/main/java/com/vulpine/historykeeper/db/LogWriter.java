package com.vulpine.historykeeper.db;

import com.vulpine.historykeeper.Config;
import com.vulpine.historykeeper.HistoryKeeper;
import com.vulpine.historykeeper.log.Actor;
import com.vulpine.historykeeper.log.Machine;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Off-thread batched writer. Game threads only ever enqueue immutable rows.
 */
public class LogWriter {
    /** One pending row. Kind decides which table/statement it goes to. With a machine, its placer is the actor. */
    public record Row(Kind kind, Object[] values, Machine machine) { }

    public enum Kind { ACTION, BLOCK, CONTAINER }

    private final Database db;
    private final LinkedBlockingQueue<Row> queue = new LinkedBlockingQueue<>();
    private final List<Thread> threads = new ArrayList<>();
    private final AtomicLong written = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    /** Rows discarded by actor_blacklist. Separate from dropped, which means backpressure. */
    private final AtomicLong filtered = new AtomicLong();
    /** Rows queued, and rows written or given up on. */
    private final AtomicLong accepted = new AtomicLong(), finished = new AtomicLong();
    private final AtomicLong lastFlushMicros = new AtomicLong();
    private volatile boolean running = true;

    private static LogWriter INSTANCE;

    public LogWriter(Database db) {
        this.db = db;
        INSTANCE = this;
    }

    public static LogWriter instance() { return INSTANCE; }

    public void start() {
        // SQLite takes one writer at a time; a second thread would only run into its lock
        int n = db.isMysql() ? Math.max(1, Config.get().writerThreads) : 1;
        for (int i = 0; i < n; i++) {
            Thread t = new Thread(this::loop, "HistoryKeeper-Writer-" + i);
            t.setDaemon(true);
            t.start();
            threads.add(t);
        }
    }

    public int queueSize() { return queue.size(); }
    public long writtenCount() { return written.get(); }
    public long droppedCount() { return dropped.get(); }
    public long filteredCount() { return filtered.get(); }
    public long lastFlushMicros() { return lastFlushMicros.get(); }
    public int threadCount() { return threads.size(); }

    public void enqueue(Row row) {
        if (!running) return;
        if (queue.size() > Config.get().queueWarnSize) {
            dropped.incrementAndGet();
            return;
        }
        accepted.incrementAndGet();
        queue.offer(row);
    }

    /** Waits until everything logged so far is in the database, at most this long. Not for the server thread. */
    public void awaitWritten(long maxMillis) {
        long goal = accepted.get(), deadline = System.currentTimeMillis() + maxMillis;
        while (finished.get() < goal && running && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(50); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
        }
    }

    // ---- convenience static entry points used by listeners ----

    /**
     * Shared preamble for every entry point below: returns the live writer, or null when
     * logging is off or this actor/dimension is filtered out. Putting the blacklist checks
     * here rather than in the callers means every caller is covered by construction - the
     * event handlers do not each have to remember them.
     */
    private static LogWriter ready(String actor, String dimension) {
        LogWriter w = INSTANCE;
        if (w == null || !HistoryKeeper.active()) return null;
        Config cfg = Config.get();
        if (!cfg.actorAllowed(actor) || !cfg.dimensionAllowed(dimension)) {
            w.filtered.incrementAndGet();
            return null;
        }
        return w;
    }

    public static void log(String category, String actor, String detail, String target) {
        log(category, actor, null, null, 0, 0, 0, target, detail);
    }

    public static void log(String category, String actor, String actorUuid, String dimension,
                           int x, int y, int z, String target, String detail) {
        log(category, new Actor(actor, actorUuid), dimension, x, y, z, target, detail);
    }

    public static void log(String category, Actor by, String dimension, int x, int y, int z, String target, String detail) {
        String actor = by.name(), actorUuid = by.uuid();
        LogWriter w = ready(actor, dimension);
        if (w == null) return;
        w.enqueue(new Row(Kind.ACTION, new Object[]{
                System.currentTimeMillis(), category, actor, actorUuid, dimension, x, y, z, target, detail
        }, by.machine()));
    }

    /**
     * A block changed by a machine, a mob, an explosion, or a fluid or fire nobody placed. In
     * dimension_break_blacklist dimensions only blocks that hold data (oldNbt is set: chests,
     * machines) are recorded.
     */
    public static void logBulkBlock(Actor by, String dimension, int x, int y, int z,
                                    String action, String oldState, String newState, byte[] oldNbt) {
        if (oldNbt == null && !Config.get().breaksAllowed(dimension)) {
            LogWriter w = ready(by.name(), dimension);
            if (w != null) w.filtered.incrementAndGet();
            return;
        }
        logBlock(by, dimension, x, y, z, action, oldState, newState, oldNbt);
    }

    public static void logBlock(Actor by, String dimension, int x, int y, int z,
                                String action, String oldState, String newState, byte[] oldNbt) {
        LogWriter w = ready(by.name(), dimension);
        if (w == null) return;
        w.enqueue(new Row(Kind.BLOCK, new Object[]{
                System.currentTimeMillis(), by.name(), by.uuid(), dimension, x, y, z,
                x >> 4, z >> 4, action, oldState, newState, oldNbt
        }, by.machine()));
    }

    public static void logContainer(String actor, String actorUuid, String dimension, int x, int y, int z,
                                    String item, int amount, String container) {
        logContainerAt(System.currentTimeMillis(), actor, actorUuid, dimension, x, y, z, item, amount, container);
    }

    public static void logContainerAt(long ts, String actor, String actorUuid, String dimension, int x, int y, int z,
                                      String item, int amount, String container) {
        LogWriter w = ready(actor, dimension);
        if (w == null) return;
        w.enqueue(new Row(Kind.CONTAINER, new Object[]{
                ts, actor, actorUuid, dimension, x, y, z, item, amount, container
        }, null));
    }

    // ---- worker ----

    private void loop() {
        List<Row> batch = new ArrayList<>();
        while (running || !queue.isEmpty()) {
            try {
                Row first = queue.poll(Config.get().flushIntervalMs, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (first == null) continue;
                batch.add(first);
                queue.drainTo(batch, Math.max(1, Config.get().batchSize) - 1);
                flush(batch);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                HistoryKeeper.LOGGER.error("[HistoryKeeper] writer failure", e);
            } finally {
                batch.clear();
            }
        }
    }

    /** Waits between attempts to write a batch, about a minute in total. */
    private static final long[] RETRY_MS = {0, 250, 1_000, 5_000, 15_000, 40_000};

    /**
     * Writes a batch, retrying when it fails: a restarted database or a connection it closed
     * while idle used to cost the whole batch. New rows keep queueing meanwhile, up to
     * queue_limit. A shutdown gets the immediate retry but none of the waiting.
     */
    private void flush(List<Row> batch) {
        int rows = batch.size();
        try { retry(batch); } finally { finished.addAndGet(rows); }
    }

    private void retry(List<Row> batch) {
        for (int i = 0; ; i++) {
            try {
                write(batch);
                return;
            } catch (SQLException e) {
                if (i >= RETRY_MS.length || (!running && i > 0)) {
                    // the whole batch is lost; make that visible in /hk status instead of silent
                    dropped.addAndGet(batch.size());
                    HistoryKeeper.LOGGER.error("[HistoryKeeper] failed to flush {} rows", batch.size(), e);
                    return;
                }
                if (i == 1) HistoryKeeper.LOGGER.warn("[HistoryKeeper] database write failed, retrying: {}", e.toString());
                if (running && RETRY_MS[i] > 0) {
                    try { Thread.sleep(RETRY_MS[i]); } catch (InterruptedException ie) { /* stopping: one more try */ }
                }
            }
        }
    }

    private void write(List<Row> batch) throws SQLException {
        long start = System.nanoTime();
        Connection c = null;
        try {
            c = db.borrow();
            c.setAutoCommit(false);
            try (PreparedStatement act = c.prepareStatement(
                        "INSERT INTO " + db.t("actions") +
                        " (ts,category,actor,actor_uuid,dimension,x,y,z,target,detail) VALUES (?,?,?,?,?,?,?,?,?,?)");
                 PreparedStatement blk = c.prepareStatement(
                        "INSERT INTO " + db.t("blocks") +
                        " (ts,actor_id,dim_id,x,y,z,chunk_x,chunk_z,action,old_state_id,new_state_id,old_nbt)" +
                        " VALUES (?,?,?,?,?,?,?,?,?,?,?,?)");
                 PreparedStatement ctx = c.prepareStatement(
                        "INSERT INTO " + db.t("container_tx") +
                        " (ts,actor,actor_uuid,dimension,x,y,z,item,amount,container) VALUES (?,?,?,?,?,?,?,?,?,?)")) {

                int a = 0, b = 0, x = 0;
                for (Row r : batch) {
                    Object[] v = r.values();
                    if (r.machine() != null) {
                        Placers.Placer p = Placers.of(db, c, r.machine());
                        if (p != null) {
                            int at = r.kind() == Kind.BLOCK ? 1 : 2;
                            v[at] = p.name();
                            v[at + 1] = p.uuid();
                        }
                    }
                    if (r.kind() == Kind.BLOCK) {
                        // rows are enqueued with raw strings so the game thread stays cheap;
                        // dictionary ids are resolved here, where cache misses may hit the DB
                        Dicts d = db.dicts();
                        blk.setObject(1, v[0]);
                        blk.setInt(2, d.actorId(c, (String) v[1], (String) v[2]));
                        blk.setInt(3, d.dimId(c, (String) v[3]));
                        for (int i = 4; i <= 8; i++) blk.setObject(i, v[i]);
                        blk.setInt(9, Dicts.actionId((String) v[9]));
                        blk.setObject(10, d.stateId(c, (String) v[10]));
                        blk.setObject(11, d.stateId(c, (String) v[11]));
                        blk.setObject(12, v[12]);
                        blk.addBatch();
                        b++;
                        continue;
                    }
                    PreparedStatement ps = r.kind() == Kind.ACTION ? act : ctx;
                    for (int i = 0; i < v.length; i++) ps.setObject(i + 1, v[i]);
                    ps.addBatch();
                    if (r.kind() == Kind.ACTION) a++; else x++;
                }
                if (a > 0) act.executeBatch();
                if (b > 0) blk.executeBatch();
                if (x > 0) ctx.executeBatch();
                c.commit();
                written.addAndGet(batch.size());
            } catch (SQLException e) {
                try { c.rollback(); } catch (SQLException ignored) { }
                // dictionary rows inserted in this transaction rolled back with it;
                // cached ids pointing at them would orphan every later row
                db.dicts().clearCaches();
                throw e;
            } finally {
                try { c.setAutoCommit(true); } catch (SQLException ignored) { }
            }
        } catch (SQLException e) {
            db.discardIfDead(c);
            throw e;
        } finally {
            if (c != null) db.release(c);
            lastFlushMicros.set((System.nanoTime() - start) / 1000L);
        }
    }

    public void shutdown() {
        running = false;
        for (Thread t : threads) t.interrupt();
        // drain what is left synchronously so nothing is lost on stop
        List<Row> rest = new ArrayList<>();
        queue.drainTo(rest);
        for (int i = 0; i < rest.size(); i += Math.max(1, Config.get().batchSize)) {
            flush(rest.subList(i, Math.min(rest.size(), i + Math.max(1, Config.get().batchSize))));
        }
        INSTANCE = null;
    }
}
