package com.vulpine.historykeeper.log;

import com.vulpine.historykeeper.HistoryKeeper;

import java.util.concurrent.*;

/** Shared background executor for short DB tasks that must not block the server thread. */
public final class CompletableRunner {
    private static final ExecutorService POOL = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "HistoryKeeper-Async");
        t.setDaemon(true);
        return t;
    });

    public static void run(Runnable task) {
        try {
            POOL.execute(() -> {
                try { task.run(); }
                catch (Throwable t) { HistoryKeeper.LOGGER.error("[HistoryKeeper] async task failed", t); }
            });
        } catch (RejectedExecutionException ignored) { }
    }

    public static <T> CompletableFuture<T> supply(java.util.function.Supplier<T> supplier) {
        return CompletableFuture.supplyAsync(supplier, POOL);
    }

    private CompletableRunner() { }
}
