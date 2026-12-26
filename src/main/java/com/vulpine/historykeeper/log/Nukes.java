package com.vulpine.historykeeper.log;

import com.vulpine.historykeeper.Config;
import com.vulpine.historykeeper.HistoryKeeper;
import com.vulpine.historykeeper.backup.RollbackService;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Map;
import java.util.WeakHashMap;

/**
 * Draconic Evolution's reactor and Industrial Foregoing's Infinity Nuke take blocks out of the chunk
 * directly, over several ticks, and tell nobody. Called by the mixins into their explosion classes.
 */
public final class Nukes {
    private static final class Blast {
        final Actor actor;
        final BlockPos start;
        /** The budget ran out; only blocks that hold data are recorded from here on. */
        boolean over;
        Blast(Actor actor, BlockPos start) { this.actor = actor; this.start = start; }
    }

    /** By the helper object that removes the blocks. */
    private static final Map<Object, Blast> BLASTS = new WeakHashMap<>();
    /** Who set off the calculation that ends in a blast, by where it is. */
    private static final Map<BlockPos, Actor> STARTED = new java.util.LinkedHashMap<>() {
        @Override protected boolean removeEldestEntry(Map.Entry<BlockPos, Actor> e) { return size() > 64; }
    };

    public static void started(ServerLevel level, BlockPos pos) {
        if (!Causes.tracked(level)) return;
        Actor by = Causes.acting(level, pos);
        if (by != null) STARTED.put(pos.immutable(), by);
    }

    public static void planned(Object helper, ServerLevel level, BlockPos start) {
        Actor by = STARTED.remove(start);
        if (!HistoryKeeper.active() || !Config.get().logExplosions || !Causes.tracked(level)) return;
        BLASTS.put(helper, new Blast(by != null ? by : new Actor("EXPLOSION", null), start.immutable()));
    }

    /** These get far bigger than explosion_block_limit, so they are recorded for as long as the budget lasts. */
    public static void removing(Object helper, ServerLevel level, BlockPos pos) {
        Blast b = BLASTS.get(helper);
        if (b == null || !HistoryKeeper.active() || RollbackService.applying()) return;
        try {
            BlockState old = level.getBlockState(pos);
            if (old.isAir() || b.over && !old.hasBlockEntity()) return;
            if (BlastBudget.take(1)) {
                BlockChanges.nuked(level, b.actor, pos.immutable(), old);
            } else if (!b.over) {
                b.over = true;
                BlockChanges.unrecorded(level, b.actor, b.start, "destroyed more blocks than explosion_budget allows (the rest is not logged)");
            }
        } catch (RuntimeException | LinkageError e) {
            HistoryKeeper.swallow("logging a nuke at " + pos, e);
        }
    }

    static void reset() { BLASTS.clear(); STARTED.clear(); }

    private Nukes() { }
}
