package com.vulpine.historykeeper.log;

import com.vulpine.historykeeper.Config;
import com.vulpine.historykeeper.HistoryKeeper;
import com.vulpine.historykeeper.backup.RollbackService;
import com.vulpine.historykeeper.db.LogWriter;
import com.vulpine.historykeeper.util.BlockUtil;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BubbleColumnBlock;
import net.minecraft.world.level.block.BushBlock;
import net.minecraft.world.level.block.Fallable;
import net.minecraft.world.level.block.GrowingPlantBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.TntBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.common.util.BlockSnapshot;
import net.neoforged.neoforge.event.level.BlockEvent;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Sees every block change of a level as it happens, with the old and new state. {@link Causes} says
 * who is behind it; what has no cause (growth, decay, redstone, machines, natural lava) is left out.
 */
public final class BlockChanges {
    private static final Actor LAVA = new Actor("#lava", null);
    private static final Actor WATER = new Actor("#water", null);
    private static final Actor FIRE = new Actor("#fire", null);

    // ---------- called by the mixins ----------

    /** Before a block changes: keeps the data of a block that is about to go. */
    public static void before(Level level, BlockPos pos, BlockState now) {
        if (Causes.idle() || !Causes.tracked(level) || !HistoryKeeper.active() || RollbackService.applying()) return;
        try {
            BlockState old = level.getBlockState(pos);
            if (old.getBlock() == now.getBlock() || !old.hasBlockEntity()) return;
            Causes.Tick t = Causes.tick(level);
            Causes.Pending p = t.announced.get(pos.asLong());
            if (p != null && p.nbt != null) return;
            byte[] nbt = BlockUtil.blockEntityNbt((ServerLevel) level, pos);
            if (nbt != null) t.saved.put(pos.asLong(), nbt);
        } catch (RuntimeException | LinkageError e) {
            HistoryKeeper.swallow("reading the block at " + pos, e);
        }
    }

    /** After a block changed, before its neighbours hear of it. */
    public static void after(Level level, BlockPos pos, BlockState old, BlockState now) {
        // This runs for every block update on the server; the two checks that end most calls come first.
        if (old == null || now == null || old.getBlock() == now.getBlock()) return;
        if (Causes.idle() && !lavaSource(now)) return;
        if (!Causes.tracked(level) || !HistoryKeeper.active() || RollbackService.applying()) return;
        try {
            changed((ServerLevel) level, pos, old, now);
        } catch (RuntimeException | LinkageError e) {
            HistoryKeeper.swallow("logging a block change at " + pos, e);
        }
    }

    // ---------- events ----------

    /** A placement event: once for each block, whichever comes first, this or the change itself. */
    static void placed(ServerLevel level, Entity entity, BlockEvent.EntityPlaceEvent event) {
        List<BlockSnapshot> steps = event instanceof BlockEvent.EntityMultiPlaceEvent multi
                ? multi.getReplacedBlockSnapshots() : List.of(event.getBlockSnapshot());
        // Building a wither changes the skulls several times in one placement. Only the state before the first counts.
        Map<BlockPos, BlockState> first = new LinkedHashMap<>();
        for (BlockSnapshot s : steps) first.putIfAbsent(s.getPos().immutable(), s.getState());

        Actor by = entity == null ? new Actor("SERVER", null) : Actor.of(entity);
        boolean log = Config.get().logBlockPlace;
        Causes.Tick t = Causes.tick(level);
        first.forEach((pos, old) -> {
            BlockState now = level.getBlockState(pos);
            if (now == old) { // about to happen
                if (steps.size() == 1) announce(level, pos, new Causes.Pending(by, "place", false, log, old, null));
                else t.logged.put(pos.asLong(), now); // placed and gone again
                return;
            }
            if (t.logged.get(pos.asLong()) == now) return;
            if (spreads(now)) Causes.own(level, pos, by.playerOnly());
            if (log) log(level, t, by, pos, gone(old, now) ? "break" : "place", old, now, null, false);
            else t.logged.put(pos.asLong(), now);
        });
    }

    static void announce(ServerLevel level, BlockPos pos, Causes.Pending p) {
        Causes.tick(level).announced.put(pos.asLong(), p);
    }

    /** Fluids turning to stone, and lava lighting a fire. */
    static void byFluid(ServerLevel level, BlockPos pos, BlockPos fluid, BlockState old, BlockState now) {
        if (old == now) return;
        Actor by = Causes.fluidOwner(level, fluid);
        boolean fire = now.getBlock() instanceof BaseFireBlock;
        if (by == null) return; // natural lava
        announce(level, pos, new Causes.Pending(by, fire ? "burn" : "flow", false,
                fire ? Config.get().logFire : Config.get().logFluids, old, null));
    }

    /** Announced changes made by mods that write to the chunk directly. */
    static void logMissed(Level level, Causes.Tick t) {
        t.announced.forEach((key, p) -> {
            BlockPos pos = BlockPos.of(key);
            if (p.happened || !p.log || p.old.isAir() || !level.isLoaded(pos)) return;
            BlockState now = level.getBlockState(pos);
            if (now.getBlock() == p.old.getBlock() || p.action.equals("place")) return;
            write(level, p.actor, pos, p.action, p.old, now, p.nbt, p.bulk);
        });
    }

    // ---------- sorting out a change ----------

    private static void changed(ServerLevel level, BlockPos pos, BlockState old, BlockState now) {
        Causes.Kind kind = Causes.at(level, pos);
        Causes.Tick t = Causes.tick(level);
        long key = pos.asLong();
        byte[] saved = t.saved.remove(key);
        BlockState logged = t.logged.get(key);
        // the second report of a placement, or an outer change that something it set off already replaced
        if (logged != null && (logged == now || level.getBlockState(pos) != now)) return;

        boolean gone = gone(old, now);
        Config cfg = Config.get();

        Causes.Pending p = t.announced.get(key);
        if (p != null) {
            boolean first = !p.happened;
            p.happened = true;
            if (spreads(now)) Causes.own(level, pos, p.actor.playerOnly());
            if (!p.log || p.action.equals("flow") && repeated(level, pos, old, now)) return;
            String action = old.isAir() && (p.action.equals("explode") || p.action.equals("break")) ? "place" : p.action; // fire after a blast
            log(level, t, p.actor, pos, action, old, now, first && p.nbt != null ? p.nbt : saved, p.bulk);
            return;
        }

        if (gone && kind != Causes.Kind.PLAYER && kind != Causes.Kind.COMMAND && !isFluid(old) && !isFire(old)) {
            // Torches, signs, doors and the like that fall off when what held them goes
            Causes.Removal r = t.removedBeside(pos);
            if (r != null && (r.actor().uuid() != null || !trivial(old))) {
                log(level, t, r.actor(), pos, r.action(), old, now, saved, r.actor().uuid() == null);
                return;
            }
        }
        switch (kind) {
            case COMMAND, PLAYER -> {
                Actor by = Causes.actor();
                if (spreads(now)) Causes.own(level, pos, by.playerOnly());
                if (kind == Causes.Kind.COMMAND && !cfg.logCommandChanges) return;
                if (gone ? cfg.logBlockBreak : cfg.logBlockPlace) {
                    log(level, t, by, pos, gone ? "break" : "place", old, now, saved, false);
                }
            }
            case MOB -> byMob(level, t, pos, old, now, gone, saved, cfg);
            case FLUID -> byFlow(level, t, pos, old, now, saved, cfg);
            case FIRE -> byFire(level, t, pos, old, now, saved, cfg);
            case NONE -> {
                // a source out of nowhere: a dispenser or a mod
                if (cfg.logFluids && old.isAir() && lavaSource(now) && !repeated(level, pos, old, now)) {
                    log(level, t, LAVA, pos, "flow", old, now, null, true);
                }
            }
        }
    }

    private static void byMob(ServerLevel level, Causes.Tick t, BlockPos pos, BlockState old, BlockState now,
                              boolean gone, byte[] saved, Config cfg) {
        boolean spreads = isFluid(now) && !gone || isFire(now);
        if (isFluid(old) || isFire(old)) return;
        if (old.isAir() ? !spreads
                // grazing, trampling, sand starting to fall
                : trivial(old) || old.getBlock() instanceof Fallable || now.is(Blocks.DIRT) || now.is(Blocks.GRASS_BLOCK)) return;
        Actor by = Causes.actor();
        if (spreads) Causes.own(level, pos, by.playerOnly());
        if (cfg.logMobChanges) log(level, t, by, pos, "mob", old, now, saved, true);
    }

    private static void byFlow(ServerLevel level, Causes.Tick t, BlockPos pos, BlockState old, BlockState now,
                               byte[] saved, Config cfg) {
        if (!isFluid(now) || isFluid(old) && old.getFluidState().getType().isSame(now.getFluidState().getType())) return;
        Actor by = Causes.spreader(level);
        Causes.own(level, pos, by);
        if (!cfg.logFluids) return;
        // Without an owner only destroyed blocks count.
        if (by == null && (old.isAir() || isFluid(old) || isFire(old) || trivial(old))) return;
        if (repeated(level, pos, old, now)) return;
        Actor name = by != null ? by : now.getFluidState().is(FluidTags.LAVA) ? LAVA : WATER;
        log(level, t, name, pos, "flow", old, now, saved, by == null);
    }

    private static void byFire(ServerLevel level, Causes.Tick t, BlockPos pos, BlockState old, BlockState now,
                               byte[] saved, Config cfg) {
        // what burns need not leave air: Supplementaries leaves ash
        if (isFire(old) || old.isAir() && !isFire(now)) return;
        Actor by = Causes.spreader(level);
        if (isFire(now)) Causes.own(level, pos, by);
        if (!cfg.logFire || by == null && (old.isAir() || trivial(old))) return;
        log(level, t, by != null ? by : FIRE, pos, "burn", old, now, saved, by == null);
    }

    // ---------- repeated flows ----------

    private static final class Repeat {
        BlockState old, now;
        long since;
        int count;
    }

    private static final int REPEATS = 3;
    private static final long REPEAT_MS = 10 * 60_000L;
    private static final int MAX_REPEATS = 20_000;
    private static final Map<ResourceKey<Level>, Long2ObjectLinkedOpenHashMap<Repeat>> FLOWS = new HashMap<>();

    /** A cobblestone generator does the same thing at the same place all day; three rows per ten minutes will do. */
    private static boolean repeated(Level level, BlockPos pos, BlockState old, BlockState now) {
        Long2ObjectLinkedOpenHashMap<Repeat> m = FLOWS.computeIfAbsent(level.dimension(), d -> new Long2ObjectLinkedOpenHashMap<>());
        // the two halves of a generator's cycle are told apart by what they end in
        long key = pos.asLong() * 31 + now.getBlock().hashCode();
        Repeat r = m.getAndMoveToLast(key);
        long time = System.currentTimeMillis();
        if (r == null) {
            m.putAndMoveToLast(key, r = new Repeat());
            if (m.size() > MAX_REPEATS) m.removeFirst();
        }
        if (r.old == null || r.old.getBlock() != old.getBlock() || r.now.getBlock() != now.getBlock() || time - r.since > REPEAT_MS) {
            r.old = old; r.now = now; r.since = time; r.count = 0;
        }
        return ++r.count > REPEATS;
    }

    /** After a rollback the same flow is news again. */
    public static void forgetFlows() { FLOWS.clear(); }

    // ---------- writing ----------

    private static void log(Level level, Causes.Tick t, Actor by, BlockPos pos, String action,
                            BlockState old, BlockState now, byte[] nbt, boolean bulk) {
        long key = pos.asLong();
        t.logged.put(key, now);
        if (!old.isAir()) t.removed.put(key, new Causes.Removal(by, action));
        write(level, by, pos, action, old, now, nbt, bulk);
    }

    private static void write(Level level, Actor by, BlockPos pos, String action, BlockState old, BlockState now,
                              byte[] nbt, boolean bulk) {
        String dim = BlockUtil.dimKey(level), was = BlockUtil.serialize(old), is = now.isAir() ? null : BlockUtil.serialize(now);
        if (bulk) LogWriter.logBulkBlock(by.name(), by.uuid(), dim, pos.getX(), pos.getY(), pos.getZ(), action, was, is, nbt);
        else LogWriter.logBlock(by.name(), by.uuid(), dim, pos.getX(), pos.getY(), pos.getZ(), action, was, is, nbt);
    }

    // ---------- kinds of blocks ----------

    private static boolean isFluid(BlockState s) {
        return s.getBlock() instanceof LiquidBlock || s.getBlock() instanceof BubbleColumnBlock;
    }

    private static boolean isFire(BlockState s) { return s.getBlock() instanceof BaseFireBlock; }

    private static boolean lavaSource(BlockState s) {
        return s.getBlock() instanceof LiquidBlock && s.getFluidState().isSource() && s.getFluidState().is(FluidTags.LAVA);
    }

    /** Nothing left, or only the water a waterlogged block stood in. */
    private static boolean gone(BlockState old, BlockState now) {
        return now.isAir() || isFluid(now) && !isFluid(old) && !old.getFluidState().isEmpty()
                && old.getFluidState().getType().isSame(now.getFluidState().getType());
    }

    /** What a block's placer stays responsible for after placing it. */
    private static boolean spreads(BlockState s) {
        return isFluid(s) || isFire(s) || s.getBlock() instanceof TntBlock;
    }

    /** Wild growth that fire, water and mobs clear all the time. */
    private static boolean trivial(BlockState s) {
        Block b = s.getBlock();
        return b instanceof BushBlock || b instanceof GrowingPlantBlock || b instanceof SnowLayerBlock
                || s.canBeReplaced() || s.is(BlockTags.LEAVES);
    }

    private BlockChanges() { }
}
