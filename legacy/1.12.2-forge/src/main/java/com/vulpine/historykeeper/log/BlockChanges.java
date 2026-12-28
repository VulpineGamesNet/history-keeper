package com.vulpine.historykeeper.log;

import com.vulpine.historykeeper.Config;
import com.vulpine.historykeeper.HistoryKeeper;
import com.vulpine.historykeeper.backup.RollbackService;
import com.vulpine.historykeeper.db.LogWriter;
import com.vulpine.historykeeper.util.BlockUtil;
import net.minecraft.block.Block;
import net.minecraft.block.BlockFalling;
import net.minecraft.block.BlockLiquid;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.init.Blocks;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.SoundCategory;
import net.minecraft.util.SoundEvent;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.IWorldEventListener;
import net.minecraft.world.World;
import net.minecraftforge.fml.relauncher.ReflectionHelper;

import java.lang.reflect.Field;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Sees every block change of a world as it happens, with the old and new state. It is the same hook
 * the server uses to tell clients about changes, so no coremod is needed and changes another mod
 * cancels never show up. {@link Causes} says who is behind a change; ordinary world activity such as
 * growth, decay, redstone and natural lava has no cause and is left out.
 */
final class BlockChanges implements IWorldEventListener {
    private static final Actor LAVA = new Actor("#lava", null);
    private static final Actor WATER = new Actor("#water", null);
    private static final Actor FIRE = new Actor("#fire", null);

    /** Blocks that turn into each other while working. Neither direction is a change worth a row. */
    private static final Map<Block, Block> SAME = new IdentityHashMap<>();
    static {
        SAME.put(Blocks.FLOWING_WATER, Blocks.WATER);
        SAME.put(Blocks.FLOWING_LAVA, Blocks.LAVA);
        SAME.put(Blocks.LIT_FURNACE, Blocks.FURNACE);
        SAME.put(Blocks.LIT_REDSTONE_LAMP, Blocks.REDSTONE_LAMP);
        SAME.put(Blocks.LIT_REDSTONE_ORE, Blocks.REDSTONE_ORE);
        SAME.put(Blocks.REDSTONE_TORCH, Blocks.UNLIT_REDSTONE_TORCH);
        SAME.put(Blocks.POWERED_REPEATER, Blocks.UNPOWERED_REPEATER);
        SAME.put(Blocks.POWERED_COMPARATOR, Blocks.UNPOWERED_COMPARATOR);
        SAME.put(Blocks.DAYLIGHT_DETECTOR_INVERTED, Blocks.DAYLIGHT_DETECTOR);
    }

    /** True while the world ticks block entities, which come after all mobs and have no event of their own. */
    private static final Field TICKING_TILES = ReflectionHelper.findField(World.class, "processingLoadedTiles", "field_147481_N");

    private static final int BREAK_EFFECT = 2001;

    private final World world;
    private final String dim;

    BlockChanges(World world) {
        this.world = world;
        this.dim = BlockUtil.dimKey(world);
    }

    @Override
    public void notifyBlockUpdate(World world, BlockPos pos, IBlockState old, IBlockState now, int flags) {
        // This runs for every block update on the server; the two checks that end most calls come first.
        if (old == now || old == null || now == null) return;
        Block from = old.getBlock(), to = now.getBlock();
        if (from == to || SAME.getOrDefault(from, from) == SAME.getOrDefault(to, to)) return;
        if (!HistoryKeeper.active() || Worldgen.running()) return;
        boolean remote = !Causes.onServerThread();
        if (!remote && RollbackService.applying()) return;
        try {
            if (remote) byRemote(world, pos, old, now); else changed(world, pos, old, now);
        } catch (RuntimeException | LinkageError e) {
            HistoryKeeper.swallow("logging a block change at " + pos, e);
        }
    }

    /** A change by an RCON command, on its own thread: nothing here may touch what the server thread keeps. */
    private void byRemote(World world, BlockPos pos, IBlockState old, IBlockState now) {
        Causes.Remote r = Causes.remote();
        if (r == null || !Config.get().logCommandChanges) return;
        boolean toAir = now.getMaterial() == Material.AIR;
        LogWriter.logBlock(r.actor.name, r.actor.uuid, dim, pos.getX(), pos.getY(), pos.getZ(), toAir ? "break" : "place",
                BlockUtil.serialize(old), toAir ? null : BlockUtil.serialize(now), r.doomed.remove(pos.toLong()));
    }

    private void changed(World world, BlockPos pos, IBlockState old, IBlockState now) {
        Block from = old.getBlock();
        if (Causes.interim(world, pos, old)) return;
        if (from == Blocks.FIRE) Causes.wentOut(world, pos);
        boolean toAir = now.getMaterial() == Material.AIR;
        Config cfg = Config.get();

        Causes.Pending p = Causes.announced(world, pos);
        if (p != null) {
            if (spreads(now)) Causes.own(world, pos, player(p.actor));
            if (toAir && !p.action.equals("explode")) Causes.done(world, pos);
            if (!p.log) return;
            byte[] nbt = p.nbt;
            p.nbt = null;
            if (toAir && p.bulk) {
                logBulk(world, p.actor, pos, p.action, old, nbt);
            } else {
                log(world, p.actor, pos, toAir ? p.action : "place", old, now, nbt);
            }
            return;
        }

        Causes.Kind kind = Causes.at(world, pos);
        if (toAir && kind != Causes.Kind.PLAYER && kind != Causes.Kind.COMMAND && collapsed(world, pos, old, now)) return;
        switch (kind) {
            case COMMAND:
                if (!cfg.logCommandChanges) return;
                byCause(world, pos, old, now, toAir, cfg);
                return;
            case PLAYER:
                byCause(world, pos, old, now, toAir, cfg);
                return;
            case MOB:
                if (byMob(world, pos, old, now, toAir, cfg)) return;
                break;
            default:
                break;
        }
        byNature(world, pos, old, now, toAir, cfg);
    }

    private void byCause(World world, BlockPos pos, IBlockState old, IBlockState now, boolean toAir, Config cfg) {
        Actor by = Causes.actor();
        if (spreads(now)) Causes.own(world, pos, player(by));
        if (toAir ? cfg.logBlockBreak : cfg.logBlockPlace) log(world, by, pos, toAir ? "break" : "place", old, now, null);
    }

    /** @return false when the change is not the mob's doing after all. */
    private boolean byMob(World world, BlockPos pos, IBlockState old, IBlockState now, boolean toAir, Config cfg) {
        if (tickingTiles(world)) return false;
        Block to = now.getBlock();
        boolean spreads = now.getMaterial().isLiquid() || now.getMaterial() == Material.FIRE;
        if (old.getMaterial() == Material.AIR) {
            // Something appeared: only fire and fluids matter, the rest is sand landing nearby and the like.
            if (!spreads) return true;
        } else if (old.getMaterial().isLiquid() || old.getMaterial() == Material.FIRE) {
            return false;
        } else if (trivial(old) || old.getBlock() instanceof BlockFalling
                || to == Blocks.DIRT || to == Blocks.GRASS || to.hasTileEntity(now) && !toAir) {
            return true; // grazing, trampling, sand starting to fall, machines
        }
        Actor by = Causes.actor();
        if (spreads) Causes.own(world, pos, player(by));
        if (!cfg.logMobChanges) return true;
        if (toAir) {
            logBulk(world, by, pos, "mob", old, null);
        } else {
            log(world, by, pos, "mob", old, now, null);
        }
        return true;
    }

    /** Fluids and fire, traced to whoever placed them. Unowned ones count only where they destroy something. */
    private void byNature(World world, BlockPos pos, IBlockState old, IBlockState now, boolean toAir, Config cfg) {
        Material was = old.getMaterial(), is = now.getMaterial();
        boolean wasEmpty = was == Material.AIR;

        if (is.isLiquid()) {
            Actor by = Causes.fluidOwner(world, pos, is);
            Causes.own(world, pos, by);
            if (!cfg.logFluids) return;
            if (by != null) log(world, by, pos, "flow", old, now, null);
            else if (!wasEmpty && !was.isLiquid() && was != Material.FIRE && !trivial(old)) {
                log(world, is == Material.LAVA ? LAVA : WATER, pos, "flow", old, now, null);
            } else if (wasEmpty && now.getBlock() == Blocks.FLOWING_LAVA && now.getValue(BlockLiquid.LEVEL) == 0) {
                log(world, LAVA, pos, "flow", old, now, null); // a source out of nowhere: a dispenser or a mod
            }
        } else if (is == Material.FIRE) {
            Actor by = Causes.fireOwner(world, pos);
            Causes.own(world, pos, by);
            if (!cfg.logFire) return;
            if (by != null || !wasEmpty && !trivial(old)) log(world, by != null ? by : FIRE, pos, "burn", old, now, null);
        } else if (was.isLiquid()) {
            if (toAir || !cfg.logFluids) return; // drying up
            Actor by = Causes.owner(world, pos);
            if (by == null) by = Causes.fluidOwner(world, pos, null);
            if (by != null) log(world, by, pos, "flow", old, now, null); // lava and water made stone
        } else if (toAir && !wasEmpty && was != Material.FIRE && cfg.logFire && touchesFire(world, pos)
                && (was.getCanBurn() || Blocks.FIRE.getFlammability(old.getBlock()) > 0)) {
            // Not Block.getFlammability(world, pos): the block is gone, and Dynamic Trees crashes when asked then.
            Actor by = Causes.fireOwner(world, pos);
            if (by != null || !trivial(old)) log(world, by != null ? by : FIRE, pos, "burn", old, now, null);
        }
    }

    /** Torches, signs, doors and the like that fall off when what held them goes; whoever took that away did this too. */
    private boolean collapsed(World world, BlockPos pos, IBlockState old, IBlockState now) {
        Material was = old.getMaterial();
        if (was == Material.AIR || was.isLiquid() || was == Material.FIRE) return false;
        Causes.Removal r = Causes.removedBeside(world, pos);
        if (r == null || r.actor.uuid == null && trivial(old)) return false;
        log(world, r.actor, pos, r.action, old, now, null);
        return true;
    }

    private void log(World world, Actor by, BlockPos pos, String action, IBlockState old, IBlockState now, byte[] nbt) {
        if (nbt == null) nbt = Causes.supported(world, pos);
        if (old.getMaterial() != Material.AIR) Causes.removed(world, pos, by, action);
        LogWriter.logBlock(by.name, by.uuid, dim, pos.getX(), pos.getY(), pos.getZ(), action,
                BlockUtil.serialize(old), now.getMaterial() == Material.AIR ? null : BlockUtil.serialize(now), nbt);
    }

    private void logBulk(World world, Actor by, BlockPos pos, String action, IBlockState old, byte[] nbt) {
        if (nbt == null) nbt = Causes.supported(world, pos);
        Causes.removed(world, pos, by, action);
        LogWriter.logBulkBlock(by.name, by.uuid, dim, pos.getX(), pos.getY(), pos.getZ(), action, BlockUtil.serialize(old), nbt);
    }

    /** What a block's placer stays responsible for after placing it. */
    private static boolean spreads(IBlockState s) {
        Material m = s.getMaterial();
        return m.isLiquid() || m == Material.FIRE || m == Material.TNT;
    }

    private static Actor player(Actor a) { return a.uuid == null ? null : a; }

    /** Wild growth that fire, water and mobs clear all the time. */
    private static boolean trivial(IBlockState s) {
        Material m = s.getMaterial();
        return m == Material.PLANTS || m == Material.VINE || m == Material.LEAVES || m == Material.SNOW;
    }

    private static boolean touchesFire(World world, BlockPos pos) {
        for (EnumFacing f : EnumFacing.values()) {
            BlockPos n = pos.offset(f);
            if (world.getBlockState(n).getMaterial() == Material.FIRE || Causes.justWentOut(world, n)) return true;
        }
        return false;
    }

    private static boolean tickingTiles(World world) {
        try {
            return TICKING_TILES.getBoolean(world);
        } catch (IllegalAccessException e) {
            return false;
        }
    }

    /**
     * World.destroyBlock announces the break this way while the block is still there. It is how withers,
     * dragons and cyclopes break blocks, and the only chance to keep what a chest holds.
     */
    @Override
    public void playEvent(EntityPlayer player, int type, BlockPos pos, int data) {
        if (type != BREAK_EFFECT || !HistoryKeeper.active()) return;
        try {
            if (!Causes.onServerThread()) {
                Causes.Remote r = Causes.remote();
                byte[] nbt = r == null ? null : BlockUtil.tileNbt(world, pos);
                if (nbt != null) r.doomed.put(pos.toLong(), nbt);
            } else if (!RollbackService.applying()) {
                Causes.saveDoomed(world, pos);
            }
        } catch (RuntimeException | LinkageError e) {
            HistoryKeeper.swallow("reading the block at " + pos, e);
        }
    }

    // ---------- the rest of the interface is of no interest ----------

    @Override public void notifyLightSet(BlockPos pos) { }
    @Override public void markBlockRangeForRenderUpdate(int x1, int y1, int z1, int x2, int y2, int z2) { }
    @Override public void playSoundToAllNearExcept(EntityPlayer player, SoundEvent sound, SoundCategory category,
                                                   double x, double y, double z, float volume, float pitch) { }
    @Override public void playRecord(SoundEvent sound, BlockPos pos) { }
    @Override public void spawnParticle(int id, boolean ignoreRange, double x, double y, double z,
                                        double dx, double dy, double dz, int... params) { }
    @Override public void spawnParticle(int id, boolean ignoreRange, boolean minimise, double x, double y, double z,
                                        double dx, double dy, double dz, int... params) { }
    @Override public void onEntityAdded(Entity entity) { }
    @Override public void onEntityRemoved(Entity entity) { }
    @Override public void broadcastSound(int id, BlockPos pos, int data) { }
    @Override public void sendBlockBreakProgress(int breakerId, BlockPos pos, int progress) { }
}
