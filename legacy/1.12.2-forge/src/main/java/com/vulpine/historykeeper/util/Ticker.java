package com.vulpine.historykeeper.util;

import com.vulpine.historykeeper.HistoryKeeper;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/** Runs one slice of queued work at the end of each tick. The server's own task queue would run it all at once. */
public final class Ticker {
    private static final Queue<Runnable> QUEUE = new ConcurrentLinkedQueue<>();

    public static void next(Runnable slice) { QUEUE.add(slice); }

    public static void run() {
        Runnable r = QUEUE.poll();
        if (r == null) return;
        try {
            r.run();
        } catch (RuntimeException | LinkageError e) {
            HistoryKeeper.swallow("doing work spread over ticks", e);
        }
    }

    private Ticker() { }
}
