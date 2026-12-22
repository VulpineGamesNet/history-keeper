package com.vulpine.historykeeper.log;

import com.vulpine.historykeeper.db.LogWriter;
import com.vulpine.historykeeper.util.BlockUtil;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Snapshots the non-player slots of a menu on open and diffs them on close,
 * producing "took"/"put" rows. This catches chest looting without per-click hooks.
 *
 * The block a menu belongs to is read from the menu itself where possible. The last right-clicked
 * block is only a fallback, and only within the tick of the click: used unconditionally it filed
 * backpacks and wireless terminals under whatever block the player had touched last.
 */
public final class ContainerTracker {
    /** Container names with this prefix are menus that belong to no block; block history skips them. */
    public static final String NO_BLOCK = "menu:";

    private record Open(Map<String, Integer> counts, BlockPos pos, String dim, String container) { }
    private record Click(BlockPos pos, String dim, String block, int tick) { }

    private static final Map<UUID, Open> OPEN = new ConcurrentHashMap<>();
    private static final Map<UUID, Click> CLICKED = new ConcurrentHashMap<>();

    public static void rememberBlock(ServerPlayer sp, BlockPos pos, String blockName) {
        CLICKED.put(sp.getUUID(), new Click(pos.immutable(), BlockUtil.dimKey(sp.level()), blockName,
                sp.server.getTickCount()));
    }

    /** The click went on to the held item (backpack, terminal), so the block did not open anything. */
    public static void forgetBlock(ServerPlayer sp) { CLICKED.remove(sp.getUUID()); }

    public static void onOpen(ServerPlayer sp, AbstractContainerMenu menu) {
        OPEN.remove(sp.getUUID());
        Map<String, Integer> counts = snapshot(menu);
        if (counts == null) return;

        BlockPos pos;
        String dim = BlockUtil.dimKey(sp.level());
        String name;
        BlockEntity be = blockOf(menu);
        Click click = CLICKED.get(sp.getUUID());
        if (be != null) {
            pos = be.getBlockPos().immutable();
            if (be.getLevel() != null) dim = BlockUtil.dimKey(be.getLevel());
            name = BuiltInRegistries.BLOCK.getKey(be.getBlockState().getBlock()).toString();
        } else if (click != null && click.tick() == sp.server.getTickCount() && click.dim().equals(dim)) {
            pos = click.pos();
            name = click.block();
        } else {
            pos = sp.blockPosition();
            name = NO_BLOCK + menuName(menu);
        }
        OPEN.put(sp.getUUID(), new Open(counts, pos, dim, name));

        StringBuilder sb = new StringBuilder();
        counts.forEach((k, v) -> sb.append(k).append(" x").append(v).append(", "));
        if (sb.length() > 2) sb.setLength(sb.length() - 2);
        LogWriter.log("containers", sp.getGameProfile().getName(), sp.getUUID().toString(),
                dim, pos.getX(), pos.getY(), pos.getZ(), name, "opened [" + sb + "]");
    }

    public static void onClose(ServerPlayer sp, AbstractContainerMenu menu) {
        Open open = OPEN.remove(sp.getUUID());
        if (open == null) return;
        Map<String, Integer> now = snapshot(menu);
        if (now == null) return;

        Map<String, Integer> delta = new HashMap<>(now);
        open.counts().forEach((k, v) -> delta.merge(k, -v, Integer::sum));
        String player = sp.getGameProfile().getName();
        String uuid = sp.getUUID().toString();
        delta.forEach((item, diff) -> {
            if (diff == 0) return;
            LogWriter.logContainer(player, uuid, open.dim(),
                    open.pos().getX(), open.pos().getY(), open.pos().getZ(),
                    item, diff, open.container());
        });
    }

    // ---------- which block is this menu? ----------

    /** Vanilla menus expose the block entity as the slot container, modded ones usually as a field. */
    private static BlockEntity blockOf(AbstractContainerMenu menu) {
        for (Slot slot : menu.slots) {
            BlockEntity be = blockOf(slot.container);
            if (be != null) return be;
        }
        for (Field f : BLOCK_ENTITY_FIELDS.get(menu.getClass())) {
            try {
                if (f.get(menu) instanceof BlockEntity be && be.getLevel() != null) return be;
            } catch (IllegalAccessException | RuntimeException ignored) { }
        }
        return null;
    }

    private static BlockEntity blockOf(Container container) {
        if (container instanceof BlockEntity be) return be;
        if (container instanceof CompoundContainer both) {
            for (Field f : COMPOUND_HALVES) {
                try {
                    if (f.get(both) instanceof BlockEntity be) return be;
                } catch (IllegalAccessException | RuntimeException ignored) { }
            }
        }
        return null;
    }

    private static final List<Field> COMPOUND_HALVES = fields(CompoundContainer.class, Container.class);

    private static final ClassValue<List<Field>> BLOCK_ENTITY_FIELDS = new ClassValue<>() {
        @Override
        protected List<Field> computeValue(Class<?> type) {
            List<Field> out = new ArrayList<>();
            for (Class<?> c = type; c != null && c != AbstractContainerMenu.class; c = c.getSuperclass()) {
                out.addAll(fields(c, BlockEntity.class));
            }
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
        } catch (RuntimeException | LinkageError ignored) { } // closed module or missing optional class
        return out;
    }

    /** getType() throws for menus registered without a type. */
    private static String menuName(AbstractContainerMenu menu) {
        try {
            return String.valueOf(BuiltInRegistries.MENU.getKey(menu.getType()));
        } catch (UnsupportedOperationException e) {
            return "container";
        }
    }

    /** Counts items in slots that are not the player's own inventory. */
    private static Map<String, Integer> snapshot(AbstractContainerMenu menu) {
        try {
            Map<String, Integer> counts = new HashMap<>();
            boolean any = false;
            for (Slot slot : menu.slots) {
                if (slot.container instanceof Inventory) continue;
                any = true;
                ItemStack st = slot.getItem();
                if (st.isEmpty()) continue;
                counts.merge(BlockUtil.itemKey(st), st.getCount(), Integer::sum);
            }
            return any ? counts : null;
        } catch (Exception e) {
            return null;
        }
    }

    public static void clear(UUID uuid) {
        OPEN.remove(uuid);
        CLICKED.remove(uuid);
    }

    private ContainerTracker() { }
}
