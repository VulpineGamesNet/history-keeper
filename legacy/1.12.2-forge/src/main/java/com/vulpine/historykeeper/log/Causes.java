package com.vulpine.historykeeper.log;

import com.vulpine.historykeeper.HistoryKeeper;
import com.vulpine.historykeeper.util.BlockUtil;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.command.CommandHandler;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraftforge.common.util.BlockSnapshot;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Works out who is behind a block change. Forge 1.12.2 reports hardly any changes with a cause, but
 * the game runs one thing at a time: events that open a player's click, a command or a mob's turn
 * set the current cause here, and changes that follow close by belong to it. World ticks start
 * without a cause, so what flows or burns there is traced back through {@link #owner}: who placed
 * the lava, water or fire it came from. Server thread only.
 */
public final class Causes {
    public enum Kind { NONE, PLAYER, COMMAND, MOB }

    /** Farther than a player reaches, for felled trees and wands; closer than chunks generate. */
    private static final double PLAYER_RANGE = 64;
    private static final double MOB_RANGE = 48;
    /** Memory guard per dimension, about 100 bytes each. The least recently used go first. */
    private static final int MAX_OWNED = 50_000;

    private static Kind kind = Kind.NONE;
    private static Entity entity;
    private static Actor actor;

    // ---------- current cause ----------

    static void player(EntityPlayer p) { kind = Kind.PLAYER; entity = p; actor = null; }
    /** Called for every mob every tick, so it only remembers it; the owner is looked up when needed. */
    static void mob(EntityLivingBase e) { kind = Kind.MOB; entity = e; actor = null; }
    /** Things shot or thrown count as whoever shot them. */
    static void projectile(Entity e) {
        kind = Kind.MOB; entity = e; actor = null;
    }
    static void command(Actor by) {
        if (onServerThread()) { kind = Kind.COMMAND; entity = null; actor = by; }
        else { REMOTE.set(new Remote(by)); Worldgen.reset(); }
    }
    static void clear() { kind = Kind.NONE; entity = null; actor = null; }

    /**
     * Forge tells when a command starts but not when it is done, and after a command block the world
     * goes on with the next fluid or fire. So this looks at the call stack, which takes microseconds
     * this way and is only needed while a command may be running.
     */
    private static final class Callers extends SecurityManager {
        boolean inCommand() {
            for (Class<?> c : getClassContext()) if (CommandHandler.class.isAssignableFrom(c)) return true;
            return false;
        }
    }
    private static final Callers CALLERS = new Callers();

    // ---------- remote console ----------

    /**
     * Minecraft 1.12.2 runs RCON commands on a thread of their own, while the game goes on. They must
     * not touch the cause above, which belongs to what the server thread is doing.
     */
    static final class Remote {
        final Actor actor;
        /** What blocks held that the command is about to destroy. */
        final Long2ObjectOpenHashMap<byte[]> doomed = new Long2ObjectOpenHashMap<>();
        Remote(Actor actor) { this.actor = actor; }
    }

    private static final ThreadLocal<Remote> REMOTE = new ThreadLocal<>();

    static boolean onServerThread() {
        MinecraftServer s = HistoryKeeper.server();
        return s != null && s.isCallingFromMinecraftThread();
    }

    /** The remote command running on this thread, or null. Not for the server thread. */
    static Remote remote() {
        Remote r = REMOTE.get();
        if (r == null || CALLERS.inCommand()) return r;
        REMOTE.remove();
        return null;
    }

    /** The cause that applies to a change at pos. */
    static Kind at(World world, BlockPos pos) {
        if (kind == Kind.COMMAND && !CALLERS.inCommand()) clear();
        if (kind == Kind.NONE || kind == Kind.COMMAND) return kind;
        double range = kind == Kind.PLAYER ? PLAYER_RANGE : MOB_RANGE;
        return entity.world == world && entity.getDistanceSq(pos) <= range * range ? kind : Kind.NONE;
    }

    static Actor actor() {
        if (actor == null) actor = Actor.of(entity);
        return actor;
    }

    /** The player or command acting right now near pos, or null. */
    static Actor acting(World world, BlockPos pos) {
        Kind k = at(world, pos);
        return k == Kind.PLAYER || k == Kind.COMMAND ? actor() : null;
    }

    // ---------- announced changes ----------

    /** A break or explosion that was announced but may still be cancelled; logged once it happens. */
    static final class Pending {
        final Actor actor;
        final String action;
        final boolean bulk;
        final boolean log;
        byte[] nbt;
        Pending(Actor actor, String action, boolean bulk, boolean log, byte[] nbt) {
            this.actor = actor; this.action = action; this.bulk = bulk; this.log = log; this.nbt = nbt;
        }
    }

    private static final Map<World, Long2ObjectOpenHashMap<Pending>> PENDING = new HashMap<>();

    static void announce(World world, BlockPos pos, Pending p) {
        PENDING.computeIfAbsent(world, w -> new Long2ObjectOpenHashMap<>()).put(pos.toLong(), p);
    }

    static Pending announced(World world, BlockPos pos) {
        if (PENDING.isEmpty()) return null;
        Long2ObjectOpenHashMap<Pending> m = PENDING.get(world);
        return m == null ? null : m.get(pos.toLong());
    }

    static void done(World world, BlockPos pos) {
        Long2ObjectOpenHashMap<Pending> m = PENDING.get(world);
        if (m != null) m.remove(pos.toLong());
    }

    /** Everything that is only true within one tick. */
    static void forgetTick() {
        if (!PENDING.isEmpty()) PENDING.clear();
        if (!REMOVED.isEmpty()) REMOVED.clear();
        if (!SUPPORTED.isEmpty()) SUPPORTED.clear();
        if (!REPLACED.isEmpty()) REPLACED.clear();
        if (!WENT_OUT.isEmpty()) WENT_OUT.clear();
    }

    // ---------- blocks that fall off when their support goes ----------

    static final class Removal {
        final Actor actor;
        final String action;
        Removal(Actor actor, String action) { this.actor = actor; this.action = action; }
    }

    private static final Map<World, Long2ObjectOpenHashMap<Removal>> REMOVED = new HashMap<>();
    private static final Map<World, Long2ObjectOpenHashMap<byte[]>> SUPPORTED = new HashMap<>();

    /** A logged change took this block away; what hung on it goes in the same tick. */
    static void removed(World world, BlockPos pos, Actor by, String action) {
        REMOVED.computeIfAbsent(world, w -> new Long2ObjectOpenHashMap<>()).put(pos.toLong(), new Removal(by, action));
    }

    static Removal removedBeside(World world, BlockPos pos) {
        if (REMOVED.isEmpty()) return null;
        Long2ObjectOpenHashMap<Removal> m = REMOVED.get(world);
        if (m == null) return null;
        for (EnumFacing f : EnumFacing.VALUES) {
            Removal r = m.get(pos.offset(f).toLong());
            if (r != null) return r;
        }
        return null;
    }

    /** Called before the neighbours of pos hear of a change: keeps the data of those that may fall off, such as sign text. */
    static void saveNeighbours(World world, BlockPos pos) {
        if (REMOVED.isEmpty()) return;
        Long2ObjectOpenHashMap<Removal> m = REMOVED.get(world);
        if (m == null || !m.containsKey(pos.toLong())) return;
        for (EnumFacing f : EnumFacing.VALUES) {
            BlockPos n = pos.offset(f);
            if (!world.isBlockLoaded(n) || world.getBlockState(n).isFullCube() || announced(world, n) != null) continue;
            byte[] nbt = BlockUtil.tileNbt(world, n);
            if (nbt != null) SUPPORTED.computeIfAbsent(world, w -> new Long2ObjectOpenHashMap<>()).put(n.toLong(), nbt);
        }
    }

    /** Called just before something breaks the block at pos. */
    static void saveDoomed(World world, BlockPos pos) {
        if (at(world, pos) == Kind.NONE || announced(world, pos) != null) return;
        byte[] nbt = BlockUtil.tileNbt(world, pos);
        if (nbt != null) SUPPORTED.computeIfAbsent(world, w -> new Long2ObjectOpenHashMap<>()).put(pos.toLong(), nbt);
    }

    static byte[] supported(World world, BlockPos pos) {
        if (SUPPORTED.isEmpty()) return null;
        Long2ObjectOpenHashMap<byte[]> m = SUPPORTED.get(world);
        return m == null ? null : m.remove(pos.toLong());
    }

    // ---------- placements that change a block more than once ----------

    private static final Map<World, Long2ObjectOpenHashMap<IBlockState>> REPLACED = new HashMap<>();

    /**
     * Building a wither changes the skulls three times within one placement, and the game reports
     * every step, but only after the last one. Only the block from before the first step counts.
     */
    static void placing(World world, List<BlockSnapshot> steps) {
        Long2ObjectOpenHashMap<IBlockState> first = new Long2ObjectOpenHashMap<>();
        for (BlockSnapshot s : steps) first.putIfAbsent(s.getPos().toLong(), s.getReplacedBlock());
        if (first.size() < steps.size()) REPLACED.put(world, first);
    }

    static boolean interim(World world, BlockPos pos, IBlockState old) {
        if (REPLACED.isEmpty()) return false;
        Long2ObjectOpenHashMap<IBlockState> m = REPLACED.get(world);
        IBlockState first = m == null ? null : m.get(pos.toLong());
        return first != null && first != old;
    }

    // ---------- ownership of fluids, fire and explosives ----------

    private static final Map<Integer, Long2ObjectLinkedOpenHashMap<Actor>> OWNED = new HashMap<>();

    static void own(World world, BlockPos pos, Actor by) {
        if (by == null) return;
        Long2ObjectLinkedOpenHashMap<Actor> m =
                OWNED.computeIfAbsent(world.provider.getDimension(), d -> new Long2ObjectLinkedOpenHashMap<>());
        m.putAndMoveToLast(pos.toLong(), by);
        if (m.size() > MAX_OWNED) m.removeFirst();
    }

    static Actor owner(World world, BlockPos pos) {
        Long2ObjectLinkedOpenHashMap<Actor> m = OWNED.get(world.provider.getDimension());
        return m == null ? null : m.getAndMoveToLast(pos.toLong());
    }

    private static final EnumFacing[] SOURCES =
            {EnumFacing.UP, EnumFacing.NORTH, EnumFacing.SOUTH, EnumFacing.WEST, EnumFacing.EAST, EnumFacing.DOWN};

    /** Owner of a neighbouring fluid of this material; null material accepts any fluid. */
    static Actor fluidOwner(World world, BlockPos pos, Material fluid) {
        if (!OWNED.containsKey(world.provider.getDimension())) return null;
        for (EnumFacing f : SOURCES) {
            BlockPos from = pos.offset(f);
            Actor a = owner(world, from);
            if (a == null) continue;
            Material m = world.getBlockState(from).getMaterial();
            if (fluid == null ? m.isLiquid() : m == fluid) return a;
        }
        return null;
    }

    /** Owner of a fire or lava close enough to have lit pos: fire climbs 4 blocks, lava lights 3 up and 2 aside. */
    static Actor fireOwner(World world, BlockPos pos) {
        if (!OWNED.containsKey(world.provider.getDimension())) return null;
        Actor best = null;
        double bestDist = Double.MAX_VALUE;
        for (BlockPos from : BlockPos.getAllInBox(pos.add(-2, -4, -2), pos.add(2, 1, 2))) {
            Actor a = owner(world, from);
            if (a == null) continue;
            Material m = world.getBlockState(from).getMaterial();
            if (m != Material.FIRE && m != Material.LAVA && !justWentOut(world, from)) continue;
            double d = from.distanceSq(pos);
            if (d < bestDist) { bestDist = d; best = a; }
        }
        return best;
    }

    private static final Map<World, LongOpenHashSet> WENT_OUT = new HashMap<>();

    /** A fire can burn the block it stands on, go out for lack of support, and still spread in the same turn. */
    static void wentOut(World world, BlockPos pos) {
        WENT_OUT.computeIfAbsent(world, w -> new LongOpenHashSet()).add(pos.toLong());
    }

    static boolean justWentOut(World world, BlockPos pos) {
        if (WENT_OUT.isEmpty()) return false;
        LongOpenHashSet s = WENT_OUT.get(world);
        return s != null && s.contains(pos.toLong());
    }

    static void unload(World world) {
        forgetTick();
        if (entity != null && entity.world == world) clear();
    }

    private Causes() { }
}
