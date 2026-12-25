package com.vulpine.historykeeper.log;

import com.vulpine.historykeeper.db.LogWriter;
import com.vulpine.historykeeper.inv.AdminView;
import com.vulpine.historykeeper.util.BlockUtil;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.inventory.Container;
import net.minecraft.inventory.IInventory;
import net.minecraft.inventory.InventoryCraftResult;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.inventory.InventoryLargeChest;
import net.minecraft.inventory.Slot;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.BlockPos;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Snapshots the non-player slots of a container on open and diffs them on close, producing
 * "took"/"put" rows. This catches chest looting without per-click hooks.
 *
 * The block a container belongs to is read from the container itself where possible. The last
 * right-clicked block is only a fallback, and only within the tick of the click.
 */
public final class ContainerTracker {
    /** Container names with this prefix belong to no block; block history skips them. */
    public static final String NO_BLOCK = "menu:";

    private static final class Open {
        final Map<String, Integer> counts; final BlockPos pos; final String dim; final String container;
        Open(Map<String, Integer> counts, BlockPos pos, String dim, String container) {
            this.counts = counts; this.pos = pos; this.dim = dim; this.container = container;
        }
    }
    private static final class Click {
        final BlockPos pos; final String dim; final String block; final int tick;
        Click(BlockPos pos, String dim, String block, int tick) {
            this.pos = pos; this.dim = dim; this.block = block; this.tick = tick;
        }
    }

    private static final Map<UUID, Open> OPEN = new ConcurrentHashMap<>();
    private static final Map<UUID, Click> CLICKED = new ConcurrentHashMap<>();

    static void rememberBlock(EntityPlayerMP sp, BlockPos pos, String block) {
        CLICKED.put(sp.getUniqueID(), new Click(pos.toImmutable(), BlockUtil.dimKey(sp.world), block, sp.server.getTickCounter()));
    }

    /** The click went on to the held item (a backpack), so the block did not open anything. */
    static void forgetBlock(EntityPlayerMP sp) { CLICKED.remove(sp.getUniqueID()); }

    static void onOpen(EntityPlayerMP sp, Container menu) {
        OPEN.remove(sp.getUniqueID());
        Map<String, Integer> counts = snapshot(menu);
        if (counts == null) return;

        BlockPos pos;
        String dim = BlockUtil.dimKey(sp.world);
        String name;
        TileEntity te = blockOf(menu);
        Click click = CLICKED.get(sp.getUniqueID());
        if (te != null) {
            pos = te.getPos().toImmutable();
            if (te.getWorld() != null) dim = BlockUtil.dimKey(te.getWorld());
            name = BlockUtil.blockKey(te.getBlockType());
        } else if (click != null && click.tick == sp.server.getTickCounter() && click.dim.equals(dim)) {
            pos = click.pos;
            name = click.block;
        } else {
            pos = new BlockPos(sp);
            name = NO_BLOCK + menu.getClass().getSimpleName();
        }
        OPEN.put(sp.getUniqueID(), new Open(counts, pos, dim, name));

        StringBuilder sb = new StringBuilder();
        counts.forEach((k, v) -> sb.append(k).append(" x").append(v).append(", "));
        if (sb.length() > 2) sb.setLength(sb.length() - 2);
        LogWriter.log("containers", sp.getGameProfile().getName(), sp.getUniqueID().toString(),
                dim, pos.getX(), pos.getY(), pos.getZ(), name, "opened [" + sb + "]");
    }

    static void onClose(EntityPlayerMP sp, Container menu) {
        Open open = OPEN.remove(sp.getUniqueID());
        if (open == null) return;
        Map<String, Integer> now = snapshot(menu);
        if (now == null) return;

        Map<String, Integer> delta = new HashMap<>(now);
        open.counts.forEach((k, v) -> delta.merge(k, -v, Integer::sum));
        delta.forEach((item, diff) -> {
            if (diff == 0) return;
            LogWriter.logContainer(sp.getGameProfile().getName(), sp.getUniqueID().toString(), open.dim,
                    open.pos.getX(), open.pos.getY(), open.pos.getZ(), item, diff, open.container);
        });
    }

    // ---------- which block is this container? ----------

    /** Vanilla containers expose the block entity as the slot inventory, modded ones usually as a field. */
    private static TileEntity blockOf(Container menu) {
        for (Slot slot : menu.inventorySlots) {
            TileEntity te = blockOf(slot.inventory);
            if (te != null) return te;
        }
        for (Field f : TILE_FIELDS.get(menu.getClass())) {
            try {
                TileEntity te = (TileEntity) f.get(menu);
                if (te != null && te.getWorld() != null) return te;
            } catch (IllegalAccessException | RuntimeException ignored) { }
        }
        return null;
    }

    private static TileEntity blockOf(IInventory inv) {
        if (inv instanceof TileEntity) return (TileEntity) inv;
        if (inv instanceof InventoryLargeChest) {
            for (Field f : CHEST_HALVES) {
                try {
                    Object half = f.get(inv);
                    if (half instanceof TileEntity) return (TileEntity) half;
                } catch (IllegalAccessException | RuntimeException ignored) { }
            }
        }
        return null;
    }

    private static final List<Field> CHEST_HALVES = fields(InventoryLargeChest.class, IInventory.class);

    private static final ClassValue<List<Field>> TILE_FIELDS = new ClassValue<List<Field>>() {
        @Override
        protected List<Field> computeValue(Class<?> type) {
            List<Field> out = new ArrayList<>();
            for (Class<?> c = type; c != null && c != Container.class; c = c.getSuperclass()) out.addAll(fields(c, TileEntity.class));
            return out;
        }
    };

    private static List<Field> fields(Class<?> owner, Class<?> wanted) {
        List<Field> out = new ArrayList<>();
        try {
            for (Field f : owner.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || !wanted.isAssignableFrom(f.getType())) continue;
                f.setAccessible(true);
                out.add(f);
            }
        } catch (RuntimeException | LinkageError ignored) { } // a field of a missing optional mod's type
        return out;
    }

    /** Items in slots that are neither the player's own nor a crafting grid. Null when there are none. */
    private static Map<String, Integer> snapshot(Container menu) {
        try {
            Map<String, Integer> counts = new HashMap<>();
            boolean any = false;
            for (Slot slot : menu.inventorySlots) {
                IInventory inv = slot.inventory;
                if (inv instanceof InventoryPlayer || inv instanceof InventoryCrafting || inv instanceof InventoryCraftResult) continue;
                if (inv instanceof AdminView) return null; // logged as an admin action instead
                any = true;
                ItemStack st = slot.getStack();
                if (!st.isEmpty()) counts.merge(BlockUtil.itemKey(st), st.getCount(), Integer::sum);
            }
            return any ? counts : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    static void clear(UUID uuid) {
        OPEN.remove(uuid);
        CLICKED.remove(uuid);
    }

    private ContainerTracker() { }
}
