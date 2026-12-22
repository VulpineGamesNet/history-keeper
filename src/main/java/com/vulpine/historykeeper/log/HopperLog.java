package com.vulpine.historykeeper.log;

import com.vulpine.historykeeper.Config;
import com.vulpine.historykeeper.HistoryKeeper;
import com.vulpine.historykeeper.db.LogWriter;
import com.vulpine.historykeeper.util.BlockUtil;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.properties.Property;
import net.neoforged.neoforge.items.IItemHandler;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Items moved by hoppers. A hopper moves a few items per second for as long as it runs, so moves
 * are summed per hopper, item and player. Moves that involve a player are written as soon as they
 * stop; the rest once per window, however often the hopper starts and stops. Until then the
 * inspector reads them from here. Server thread only.
 */
public final class HopperLog {
    /** Actor of moves no player took part in. Can be listed in actor_blacklist. */
    public static final String ACTOR = "#hopper";
    /** Container prefix: the hopper took this from the actor's inventory. */
    public static final String FROM_PLAYER = "taken-by:";
    /** Container prefix: the hopper handed this to the actor. */
    public static final String TO_PLAYER = "given-by:";
    /** Container prefix: the hopper picked up an item the actor had dropped. */
    public static final String PICKED_UP = "picked-up-by:";

    private static final long QUIET_MS = 5_000;
    private static final long WINDOW_MS = 600_000;
    /** Memory guard; beyond it everything collected so far is written early. */
    private static final int MAX_KEYS = 20_000;

    private record Key(String actor, String uuid, String dim, BlockPos pos, String item, String container) { }
    private static final class Sum { int amount; final long first; long last; Sum(long now) { first = now; } }

    private static final Map<Key, Sum> PENDING = new HashMap<>();

    public static boolean enabled(Level level) {
        return level != null && !level.isClientSide() && HistoryKeeper.active() && Config.get().logHoppers
                && Config.get().dimensionAllowed(BlockUtil.dimKey(level));
    }

    private static void add(String actor, String uuid, Level level, BlockPos pos, String item, int amount, String container) {
        if (amount == 0) return;
        long now = System.currentTimeMillis();
        Sum s = PENDING.computeIfAbsent(
                new Key(actor, uuid, BlockUtil.dimKey(level), pos.immutable(), item, container), k -> new Sum(now));
        s.amount += amount;
        s.last = now;
        if (PENDING.size() > MAX_KEYS) flush(true);
    }

    public static void player(Player p, BlockEntity hopper, ItemStack stack, String how) {
        if (stack.isEmpty() || !enabled(hopper.getLevel())) return;
        add(p.getGameProfile().getName(), p.getUUID().toString(), hopper.getLevel(), hopper.getBlockPos(),
                BlockUtil.itemKey(stack), stack.getCount(), how + blockName(hopper));
    }

    /** Only items a player threw: mob farm drops would be all volume and no information. */
    public static void pickedUp(BlockEntity hopper, ItemEntity entity, ItemStack taken) {
        if (taken.isEmpty() || !enabled(hopper.getLevel())) return;
        Entity thrower = entity.getOwner();
        if (thrower instanceof Player p) player(p, hopper, taken, PICKED_UP);
    }

    /** Logs what left the hopper during one push, at the block it faces. */
    public static void pushed(BlockEntity hopper, Map<String, Integer> before, Map<String, Integer> after) {
        Level level = hopper.getLevel();
        Direction facing = facing(hopper);
        if (facing == null) return;
        BlockPos to = hopper.getBlockPos().relative(facing);
        if (level.getBlockEntity(to) == null) return;
        before.forEach((item, n) -> {
            int moved = n - after.getOrDefault(item, 0);
            if (moved > 0) add(ACTOR, null, level, to, item, moved, blockName(hopper));
        });
    }

    public static Map<String, Integer> count(IItemHandler inv) {
        Map<String, Integer> out = new HashMap<>();
        for (int i = 0; i < inv.getSlots(); i++) {
            ItemStack st = inv.getStackInSlot(i);
            if (!st.isEmpty()) out.merge(BlockUtil.itemKey(st), st.getCount(), Integer::sum);
        }
        return out;
    }

    private static Direction facing(BlockEntity be) {
        Property<?> p = be.getBlockState().getBlock().getStateDefinition().getProperty("facing");
        return p != null && be.getBlockState().getValue(p) instanceof Direction d ? d : null;
    }

    private static String blockName(BlockEntity be) {
        return BuiltInRegistries.BLOCK.getKey(be.getBlockState().getBlock()).toString();
    }

    public interface Visitor { void move(long ts, String actor, String item, int amount, String container); }

    /** Moves at either position that are not in the database yet. */
    public static void pending(String dim, BlockPos a, BlockPos b, Visitor v) {
        PENDING.forEach((k, s) -> {
            if (k.dim().equals(dim) && (k.pos().equals(a) || k.pos().equals(b))) {
                v.move(s.last, k.actor(), k.item(), s.amount, k.container());
            }
        });
    }

    /** Writes finished sums; with all, everything. */
    public static void flush(boolean all) {
        long now = System.currentTimeMillis();
        for (Iterator<Map.Entry<Key, Sum>> it = PENDING.entrySet().iterator(); it.hasNext(); ) {
            var e = it.next();
            Key k = e.getKey();
            Sum s = e.getValue();
            boolean done = now - s.first >= WINDOW_MS || (k.uuid() != null && now - s.last >= QUIET_MS);
            if (!all && !done) continue;
            it.remove();
            LogWriter.logContainerAt(s.last, k.actor(), k.uuid(), k.dim(),
                    k.pos().getX(), k.pos().getY(), k.pos().getZ(), k.item(), s.amount, k.container());
        }
    }

    /** Passes everything through to a player's inventory and logs what really moved. */
    public record PlayerInventory(IItemHandler inner, Player player, BlockEntity hopper) implements IItemHandler {
        @Override public int getSlots() { return inner.getSlots(); }
        @Override public ItemStack getStackInSlot(int slot) { return inner.getStackInSlot(slot); }
        @Override public int getSlotLimit(int slot) { return inner.getSlotLimit(slot); }
        @Override public boolean isItemValid(int slot, ItemStack stack) { return inner.isItemValid(slot, stack); }

        @Override
        public ItemStack extractItem(int slot, int amount, boolean simulate) {
            ItemStack got = inner.extractItem(slot, amount, simulate);
            if (!simulate) HopperLog.player(player, hopper, got, FROM_PLAYER);
            return got;
        }

        @Override
        public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
            ItemStack offered = simulate ? ItemStack.EMPTY : stack.copy();
            ItemStack rest = inner.insertItem(slot, stack, simulate);
            if (!simulate) HopperLog.player(player, hopper,
                    offered.copyWithCount(offered.getCount() - rest.getCount()), TO_PLAYER);
            return rest;
        }
    }

    private HopperLog() { }
}
