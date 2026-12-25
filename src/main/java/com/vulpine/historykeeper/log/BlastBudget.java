package com.vulpine.historykeeper.log;

import com.vulpine.historykeeper.Config;

/**
 * How many blocks destroyed by blasts may still be recorded one by one. It fills up slowly, so one
 * big blast is recorded in full while a machine setting them off all day is not. Server thread only.
 */
final class BlastBudget {
    private static double left = -1;
    private static long at;

    private static void refill() {
        Config cfg = Config.get();
        long now = System.nanoTime();
        if (left < 0) left = cfg.explosionBudget;
        else left = Math.min(cfg.explosionBudget, left + (now - at) / 60e9 * cfg.explosionBudgetPerMinute);
        at = now;
    }

    /** All of it or nothing. */
    static boolean take(int blocks) {
        if (Config.get().explosionBudget < 0) return true;
        refill();
        if (blocks > left) return false;
        left -= blocks;
        return true;
    }

    static void reset() { left = -1; }

    private BlastBudget() { }
}
