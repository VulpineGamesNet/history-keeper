package com.vulpine.historykeeper.inv;

import com.vulpine.historykeeper.HistoryKeeper;
import com.vulpine.historykeeper.log.PlayerIndex;
import com.vulpine.historykeeper.util.NbtUtil;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.item.ItemStack;

import java.util.Optional;
import java.util.UUID;

/**
 * Opens a vanilla double-chest screen containing another player's inventory or
 * ender chest. Works for offline players by reading their playerdata NBT, and
 * writes changes back on close.
 */
public final class OfflineInventoryView {

    /** Opens the inventory (kind = "inventory" or "enderchest") of the target for the viewer. */
    public static boolean open(ServerPlayer viewer, UUID targetId, String targetName, String kind) {
        var server = HistoryKeeper.server();
        if (server == null) return false;
        ServerPlayer online = server.getPlayerList().getPlayer(targetId);
        HolderLookup.Provider lookup = viewer.registryAccess();

        if (online != null) {
            SimpleContainer view = new SimpleContainer(54);
            copyFrom(online, kind, view, lookup);
            openMenu(viewer, view, targetName + " - " + kind + " (live)",
                    () -> copyTo(online, kind, view, lookup));
            return true;
        }

        CompoundTag data = readPlayerData(targetId);
        if (data == null) {
            CompoundTag snap = InventoryService.load(targetId, kind, 1);
            if (snap == null) return false;
            SimpleContainer view = new SimpleContainer(54);
            fillFromSnapshot(snap, view, lookup);
            openMenu(viewer, view, targetName + " - " + kind + " (last backup)", () -> { });
            return true;
        }

        SimpleContainer view = new SimpleContainer(54);
        String listKey = kind.equals("enderchest") ? "EnderItems" : "Inventory";
        ListTag list = data.getList(listKey, 10);
        // Slots outside the 54-slot chest view (armor 100-103, offhand -106, and any
        // modded slot ids) must be carried through untouched or they would be deleted.
        ListTag untouched = new ListTag();
        for (int i = 0; i < list.size(); i++) {
            CompoundTag slotTag = list.getCompound(i);
            int slot = slotTag.getByte("Slot") & 255;
            if (slot >= view.getContainerSize()) {
                untouched.add(slotTag);
                continue;
            }
            ItemStack st = NbtUtil.loadStack(slotTag, lookup);
            view.setItem(slot, st);
        }
        openMenu(viewer, view, targetName + " - " + kind + " (offline)",
                () -> writePlayerData(targetId, data, listKey, view, untouched, lookup));
        return true;
    }

    private static void copyFrom(ServerPlayer target, String kind, SimpleContainer view, HolderLookup.Provider lookup) {
        var src = kind.equals("enderchest") ? target.getEnderChestInventory() : target.getInventory();
        for (int i = 0; i < src.getContainerSize() && i < view.getContainerSize(); i++) {
            view.setItem(i, src.getItem(i).copy());
        }
    }

    private static void copyTo(ServerPlayer target, String kind, SimpleContainer view, HolderLookup.Provider lookup) {
        var dst = kind.equals("enderchest") ? target.getEnderChestInventory() : target.getInventory();
        for (int i = 0; i < dst.getContainerSize() && i < view.getContainerSize(); i++) {
            dst.setItem(i, view.getItem(i).copy());
        }
        dst.setChanged();
        target.containerMenu.broadcastChanges();
    }

    private static void fillFromSnapshot(CompoundTag snap, SimpleContainer view, HolderLookup.Provider lookup) {
        ListTag items = snap.getList("Items", 10);
        for (int i = 0; i < items.size(); i++) {
            CompoundTag slot = items.getCompound(i);
            int idx = slot.getInt("HKSlot");
            if (idx >= 0 && idx < view.getContainerSize()) view.setItem(idx, NbtUtil.loadStack(slot, lookup));
        }
    }

    private static void openMenu(ServerPlayer viewer, SimpleContainer view, String title, Runnable onClose) {
        MenuProvider provider = new SimpleMenuProvider(
                (id, inv, p) -> new WatchedChestMenu(id, inv, view, onClose),
                Component.literal(title));
        viewer.openMenu(provider);
    }

    /** Chest menu that flushes edits back to the owner when closed. */
    public static class WatchedChestMenu extends ChestMenu {
        private final Runnable onClose;

        public WatchedChestMenu(int id, Inventory playerInv, SimpleContainer container, Runnable onClose) {
            super(net.minecraft.world.inventory.MenuType.GENERIC_9x6, id, playerInv, container, 6);
            this.onClose = onClose;
        }

        @Override
        public void removed(net.minecraft.world.entity.player.Player player) {
            super.removed(player);
            try { onClose.run(); } catch (Exception e) {
                HistoryKeeper.LOGGER.error("[HistoryKeeper] failed to save viewed inventory", e);
            }
        }
    }

    // ---------- raw playerdata access ----------

    public static CompoundTag readPlayerData(UUID id) {
        var server = HistoryKeeper.server();
        if (server == null) return null;
        try {
            java.nio.file.Path file = server.getWorldPath(net.minecraft.world.level.storage.LevelResource.PLAYER_DATA_DIR)
                    .resolve(id + ".dat");
            if (!java.nio.file.Files.exists(file)) return null;
            try (var in = java.nio.file.Files.newInputStream(file)) {
                return net.minecraft.nbt.NbtIo.readCompressed(in, net.minecraft.nbt.NbtAccounter.unlimitedHeap());
            }
        } catch (Exception e) {
            HistoryKeeper.LOGGER.error("[HistoryKeeper] could not read playerdata for {}", id, e);
            return null;
        }
    }

    private static void writePlayerData(UUID id, CompoundTag data, String listKey,
                                        SimpleContainer view, ListTag untouched, HolderLookup.Provider lookup) {
        try {
            var server = HistoryKeeper.server();
            if (server == null) return;
            // If they logged in while the screen was open, writing the file would be
            // overwritten on their next save (or duplicate items). Apply live instead.
            ServerPlayer nowOnline = server.getPlayerList().getPlayer(id);
            if (nowOnline != null) {
                var dst = listKey.equals("EnderItems") ? nowOnline.getEnderChestInventory() : nowOnline.getInventory();
                for (int i = 0; i < dst.getContainerSize() && i < view.getContainerSize(); i++) {
                    dst.setItem(i, view.getItem(i).copy());
                }
                dst.setChanged();
                nowOnline.containerMenu.broadcastChanges();
                HistoryKeeper.LOGGER.info("[HistoryKeeper] {} logged in during an offline edit; applied changes live", id);
                return;
            }
            ListTag out = new ListTag();
            for (int i = 0; i < view.getContainerSize(); i++) {
                ItemStack st = view.getItem(i);
                if (st.isEmpty()) continue;
                CompoundTag tag = NbtUtil.saveStack(st, lookup);
                tag.putByte("Slot", (byte) i);
                out.add(tag);
            }
            for (int i = 0; i < untouched.size(); i++) out.add(untouched.getCompound(i));
            data.put(listKey, out);
            java.nio.file.Path dir = server.getWorldPath(net.minecraft.world.level.storage.LevelResource.PLAYER_DATA_DIR);
            java.nio.file.Path tmp = dir.resolve(id + ".dat.tmp");
            java.nio.file.Path target = dir.resolve(id + ".dat");
            java.nio.file.Path backup = dir.resolve(id + ".dat_hkold");
            try (var os = java.nio.file.Files.newOutputStream(tmp)) {
                net.minecraft.nbt.NbtIo.writeCompressed(data, os);
            }
            java.nio.file.Files.copy(target, backup, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            java.nio.file.Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            HistoryKeeper.LOGGER.error("[HistoryKeeper] could not write playerdata for {}", id, e);
        }
    }

    private OfflineInventoryView() { }
}
