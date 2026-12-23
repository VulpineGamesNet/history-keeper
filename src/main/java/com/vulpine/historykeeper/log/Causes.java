package com.vulpine.historykeeper.log;

import com.vulpine.historykeeper.HistoryKeeper;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.common.util.FakePlayer;

import java.util.HashMap;
import java.util.Map;

/**
 * Works out who is behind a block change. The game runs one thing at a time, so whatever is running
 * (a player's click, a command, a mob's turn, one fluid or fire block spreading) is noted here and
 * the changes made meanwhile belong to it. Fluids and fire are traced back through {@link #owner}
 * to whoever placed the first of them. Machines run without a cause, so their changes are left out
 * unless they announce them with an event. Server thread only.
 */
public final class Causes {
    public enum Kind { NONE, PLAYER, COMMAND, MOB, FLUID, FIRE }

    /** Farther than a player reaches, for felled trees and wands; closer than chunks generate. */
    private static final double PLAYER_RANGE = 64;
    private static final double MOB_RANGE = 48;
    /** Memory guard per dimension, about 100 bytes each. The least recently used go first. */
    private static final int MAX_OWNED = 50_000;

    // ---------- current cause ----------

    private record Cause(Kind kind, Entity entity, Actor actor, BlockPos source) { }
    private static final Cause NOBODY = new Cause(Kind.NONE, null, null, null);
    private static Cause current = NOBODY;
    /** True while a level ticks its block entities. Machines pass real players to events there. */
    private static boolean machines;

    static void player(Player p) {
        if (!machines && !(p instanceof FakePlayer)) current = new Cause(Kind.PLAYER, p, null, null);
    }

    /** Only what destroys blocks on its own account: contraptions, minecarts and the like are machines. */
    static void entity(Entity e) {
        current = e instanceof Mob || e instanceof Projectile || e instanceof LightningBolt
                ? new Cause(Kind.MOB, e, null, null) : NOBODY;
    }

    public static void clear() { current = NOBODY; }

    private static void run(Cause cause, Runnable body) {
        Cause before = current;
        current = cause;
        try { body.run(); } finally { current = before; }
    }

    public static void command(CommandSourceStack src, Runnable body) {
        if (!serverThread(src.getServer())) { body.run(); return; }
        Actor by;
        if (src.getEntity() != null) by = Actor.of(src.getEntity());
        else by = new Actor(switch (src.getTextName()) {
            case "Server" -> "CONSOLE";
            case "@" -> "COMMAND_BLOCK";
            default -> src.getTextName();
        }, null);
        run(new Cause(Kind.COMMAND, null, by, null), body);
    }

    public static void fluid(Level level, BlockPos pos, Runnable body) {
        if (tracked(level)) run(new Cause(Kind.FLUID, null, null, pos), body); else body.run();
    }

    public static void fire(Level level, BlockPos pos, Runnable body) {
        if (tracked(level)) run(new Cause(Kind.FIRE, null, null, pos), body); else body.run();
    }

    public static void blockEntities(Level level, Runnable body) {
        if (!tracked(level)) { body.run(); return; }
        machines = true;
        try { run(NOBODY, body); } finally { machines = false; }
    }

    private static boolean serverThread(net.minecraft.server.MinecraftServer s) { return s != null && s.isSameThread(); }

    static boolean tracked(Level level) { return level instanceof ServerLevel s && serverThread(s.getServer()); }

    /** The cause that applies to a change at pos. */
    static Kind at(Level level, BlockPos pos) {
        Cause c = current;
        if (c.entity == null) return c.kind;
        double range = c.kind == Kind.PLAYER ? PLAYER_RANGE : MOB_RANGE;
        return c.entity.level() == level && c.entity.blockPosition().closerThan(pos, range) ? c.kind : Kind.NONE;
    }

    /** For PLAYER, COMMAND and MOB. */
    static Actor actor() {
        if (current.actor == null) current = new Cause(current.kind, current.entity, Actor.of(current.entity), null);
        return current.actor;
    }

    /** Whoever placed the fluid or fire that is spreading right now, or null. */
    static Actor spreader(Level level) { return current.source == null ? null : owner(level, current.source); }

    /** The player or command behind what happens right now near pos, or null. */
    static Actor acting(Level level, BlockPos pos) {
        return switch (at(level, pos)) {
            case PLAYER, COMMAND -> actor();
            case FLUID, FIRE -> spreader(level);
            default -> null;
        };
    }

    // ---------- what is only true within one tick ----------

    /** A change an event announced. It may still be cancelled, so it is logged once it happens. */
    static final class Pending {
        final Actor actor;
        final String action;
        final boolean bulk, log;
        final BlockState old;
        final byte[] nbt;
        boolean happened;
        Pending(Actor actor, String action, boolean bulk, boolean log, BlockState old, byte[] nbt) {
            this.actor = actor; this.action = action; this.bulk = bulk; this.log = log; this.old = old; this.nbt = nbt;
        }
    }

    record Removal(Actor actor, String action) { }

    static final class Tick {
        final Long2ObjectOpenHashMap<Pending> announced = new Long2ObjectOpenHashMap<>();
        /** Blocks taken away by a logged change; what hung on them goes in the same tick. */
        final Long2ObjectOpenHashMap<Removal> removed = new Long2ObjectOpenHashMap<>();
        /** Data of blocks about to go, such as sign text and chest contents. */
        final Long2ObjectOpenHashMap<byte[]> saved = new Long2ObjectOpenHashMap<>();
        /** Already logged, with the state that was logged: a placement is reported by an event and by the change. */
        final Long2ObjectOpenHashMap<BlockState> logged = new Long2ObjectOpenHashMap<>();

        Removal removedBeside(BlockPos pos) {
            if (removed.isEmpty()) return null;
            for (Direction d : Direction.values()) {
                Removal r = removed.get(pos.relative(d).asLong());
                if (r != null) return r;
            }
            return null;
        }
    }

    private static final Map<Level, Tick> TICKS = new HashMap<>();

    static Tick tick(Level level) { return TICKS.computeIfAbsent(level, l -> new Tick()); }

    /** False when nothing is going on that could make a change worth logging. Ends most calls. */
    static boolean idle() { return current == NOBODY && TICKS.isEmpty(); }

    static void forgetTick() {
        if (TICKS.isEmpty()) return;
        try {
            if (HistoryKeeper.active()) TICKS.forEach(BlockChanges::logMissed);
        } finally {
            TICKS.clear();
        }
    }

    // ---------- ownership of fluids, fire and explosives ----------

    private static final Map<ResourceKey<Level>, Long2ObjectLinkedOpenHashMap<Actor>> OWNED = new HashMap<>();

    static void own(Level level, BlockPos pos, Actor by) {
        if (by == null) return;
        Long2ObjectLinkedOpenHashMap<Actor> m = OWNED.computeIfAbsent(level.dimension(), d -> new Long2ObjectLinkedOpenHashMap<>());
        m.putAndMoveToLast(pos.asLong(), by);
        if (m.size() > MAX_OWNED) m.removeFirst();
    }

    static Actor owner(Level level, BlockPos pos) {
        Long2ObjectLinkedOpenHashMap<Actor> m = OWNED.get(level.dimension());
        return m == null ? null : m.getAndMoveToLast(pos.asLong());
    }

    /** Owner of the fluid at pos or beside it. */
    static Actor fluidOwner(Level level, BlockPos pos) {
        Actor a = owner(level, pos);
        if (a != null || !OWNED.containsKey(level.dimension())) return a;
        for (Direction d : Direction.values()) {
            BlockPos from = pos.relative(d);
            a = owner(level, from);
            if (a != null && !level.getFluidState(from).isEmpty()) return a;
        }
        return null;
    }

    static void unload(Level level) {
        TICKS.remove(level);
        if (current.entity != null && current.entity.level() == level) clear();
    }

    /** The server stopped; the next one in this process starts clean. */
    public static void reset() {
        TICKS.clear();
        OWNED.clear();
        clear();
    }

    private Causes() { }
}
