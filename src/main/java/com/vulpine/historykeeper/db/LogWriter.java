package com.vulpine.historykeeper.db;

import com.vulpine.historykeeper.Config;
import com.vulpine.historykeeper.HistoryKeeper;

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
    /** One pending row. Kind decides which table/statement it goes to. */
    public record Row(Kind kind, Object[] values) { }

    public enum Kind { ACTION, BLOCK, CONTAINER }

    private final Database db;
    private final LinkedBlockingQueue<Row> queue = new LinkedBlockingQueue<>();
    private final List<Thread> threads = new ArrayList<>();
    private final AtomicLong written = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong lastFlushMicros = new AtomicLong();
    private volatile boolean running = true;

    private static LogWriter INSTANCE;

    public LogWriter(Database db) {
        this.db = db;
        INSTANCE = this;
    }

    public static LogWriter instance() { return INSTANCE; }

    public void start() {
        int n = Math.max(1, Config.get().writerThreads);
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
    public long lastFlushMicros() { return lastFlushMicros.get(); }
    public int threadCount() { return threads.size(); }

    public void enqueue(Row row) {
        if (!running) return;
        if (queue.size() > Config.get().queueWarnSize) {
            dropped.incrementAndGet();
            return;
        }
        queue.offer(row);
    }

    // ---- convenience static entry points used by listeners ----

    public static void log(String category, String actor, String detail, String target) {
        log(category, actor, null, null, 0, 0, 0, target, detail);
    }

    public static void log(String category, String actor, String actorUuid, String dimension,
                           int x, int y, int z, String target, String detail) {
        LogWriter w = INSTANCE;
        if (w == null || !HistoryKeeper.active()) return;
        w.enqueue(new Row(Kind.ACTION, new Object[]{
                System.currentTimeMillis(), category, actor, actorUuid, dimension, x, y, z, target, detail
        }));
    }

    public static void logBlock(String actor, String actorUuid, String dimension, int x, int y, int z,
                                String action, String oldState, String newState, byte[] oldNbt) {
        LogWriter w = INSTANCE;
        if (w == null || !HistoryKeeper.active()) return;
        w.enqueue(new Row(Kind.BLOCK, new Object[]{
                System.currentTimeMillis(), actor, actorUuid, dimension, x, y, z,
                x >> 4, z >> 4, action, oldState, newState, oldNbt
        }));
    }

    public static void logContainer(String actor, String actorUuid, String dimension, int x, int y, int z,
                                    String item, int amount, String container) {
        LogWriter w = INSTANCE;
        if (w == null || !HistoryKeeper.active()) return;
        w.enqueue(new Row(Kind.CONTAINER, new Object[]{
                System.currentTimeMillis(), actor, actorUuid, dimension, x, y, z, item, amount, container
        }));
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

    private void flush(List<Row> batch) {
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
                        " (ts,actor,actor_uuid,dimension,x,y,z,chunk_x,chunk_z,action,old_state,new_state,old_nbt)" +
                        " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)");
                 PreparedStatement ctx = c.prepareStatement(
                        "INSERT INTO " + db.t("container_tx") +
                        " (ts,actor,actor_uuid,dimension,x,y,z,item,amount,container) VALUES (?,?,?,?,?,?,?,?,?,?)")) {

                int a = 0, b = 0, x = 0;
                for (Row r : batch) {
                    PreparedStatement ps = switch (r.kind()) { case ACTION -> act; case BLOCK -> blk; case CONTAINER -> ctx; };
                    Object[] v = r.values();
                    for (int i = 0; i < v.length; i++) ps.setObject(i + 1, v[i]);
                    ps.addBatch();
                    switch (r.kind()) { case ACTION -> a++; case BLOCK -> b++; case CONTAINER -> x++; }
                }
                if (a > 0) act.executeBatch();
                if (b > 0) blk.executeBatch();
                if (x > 0) ctx.executeBatch();
                c.commit();
                written.addAndGet(batch.size());
            } catch (SQLException e) {
                try { c.rollback(); } catch (SQLException ignored) { }
                throw e;
            } finally {
                try { c.setAutoCommit(true); } catch (SQLException ignored) { }
            }
        } catch (SQLException e) {
            // the whole batch is lost; make that visible in /hk status instead of silent
            dropped.addAndGet(batch.size());
            HistoryKeeper.LOGGER.error("[HistoryKeeper] failed to flush {} rows", batch.size(), e);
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
