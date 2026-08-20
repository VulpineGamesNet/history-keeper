package com.vulpine.historykeeper.log;

import com.vulpine.historykeeper.db.LogWriter;
import com.vulpine.historykeeper.util.BlockUtil;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.entity.player.Inventory;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Snapshots the non-player slots of a menu on open and diffs them on close,
 * producing "took"/"put" rows. This catches chest looting without per-click hooks.
 */
public final class ContainerTracker {
    private record Open(Map<String, Integer> counts, BlockPos pos, String dim, String container) { }

    private static final Map<UUID, Open> OPEN = new ConcurrentHashMap<>();
    private static final Map<UUID, BlockPos> LAST_BLOCK = new ConcurrentHashMap<>();
    private static final Map<UUID, String> LAST_BLOCK_NAME = new ConcurrentHashMap<>();

    public static void rememberBlock(ServerPlayer sp, BlockPos pos, String blockName) {
        LAST_BLOCK.put(sp.getUUID(), pos.immutable());
        LAST_BLOCK_NAME.put(sp.getUUID(), blockName);
    }

    public static void onOpen(ServerPlayer sp, AbstractContainerMenu menu) {
        Map<String, Integer> counts = snapshot(menu);
        if (counts == null) return;
        BlockPos pos = LAST_BLOCK.getOrDefault(sp.getUUID(), sp.blockPosition());
        String name = LAST_BLOCK_NAME.getOrDefault(sp.getUUID(), menu.getType() == null ? "container"
                : String.valueOf(net.minecraft.core.registries.BuiltInRegistries.MENU.getKey(menu.getType())));
        OPEN.put(sp.getUUID(), new Open(counts, pos, BlockUtil.dimKey(sp.level()), name));

        StringBuilder sb = new StringBuilder();
        counts.forEach((k, v) -> sb.append(k).append(" x").append(v).append(", "));
        if (sb.length() > 2) sb.setLength(sb.length() - 2);
        LogWriter.log("containers", sp.getGameProfile().getName(), sp.getUUID().toString(),
                BlockUtil.dimKey(sp.level()), pos.getX(), pos.getY(), pos.getZ(), name,
                "opened [" + sb + "]");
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
                counts.merge(key(st), st.getCount(), Integer::sum);
            }
            return any ? counts : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String key(ItemStack st) {
        return String.valueOf(net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(st.getItem()));
    }

    public static void clear(UUID uuid) {
        OPEN.remove(uuid);
        LAST_BLOCK.remove(uuid);
        LAST_BLOCK_NAME.remove(uuid);
    }

    private ContainerTracker() { }
}
