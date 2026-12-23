package com.vulpine.historykeeper.inv;

import com.vulpine.historykeeper.HistoryKeeper;
import com.vulpine.historykeeper.util.NbtUtil;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.inventory.IInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.items.ItemHandlerHelper;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Opens a vanilla double-chest screen with another player's inventory or ender chest. Works for
 * offline players by reading their playerdata, and writes changed slots back on close.
 */
public final class OfflineInventoryView {

    /**
     * @param snapshot the latest stored backup, used when there is no playerdata; may be null
     * @return false when nothing is known about this player's items
     */
    public static boolean open(EntityPlayerMP viewer, UUID targetId, String targetName, String kind, NBTTagCompound snapshot) {
        EntityPlayerMP online = online(targetId);
        if (online != null) {
            IInventory inv = inventory(online, kind);
            AdminView view = new AdminView(targetName + " - " + kind + " (live)", (slot, st) -> setLive(viewer, targetId, kind, slot, st));
            for (int i = 0; i < inv.getSizeInventory() && i < AdminView.SIZE; i++) {
                view.setInventorySlotContents(i, inv.getStackInSlot(i).copy());
            }
            view.open(viewer);
            return true;
        }

        NBTTagCompound data = readPlayerData(targetId);
        if (data == null) {
            if (snapshot == null) return false;
            AdminView view = new AdminView(targetName + " - " + kind + " (last backup, read-only)", null);
            InventoryService.decode(snapshot).forEach((slot, st) -> {
                if (slot >= 0 && slot < AdminView.SIZE) view.setInventorySlotContents(slot, st);
            });
            view.open(viewer);
            return true;
        }

        boolean ender = kind.equals("enderchest");
        Map<Integer, ItemStack> changes = new HashMap<>();
        AdminView view = new AdminView(targetName + " - " + kind + " (offline)", changes::put)
                .whenSaved(() -> { if (!changes.isEmpty()) saveOffline(viewer, targetId, kind, changes); });
        NBTTagList list = data.getTagList(ender ? "EnderItems" : "Inventory", 10);
        for (int i = 0; i < list.tagCount(); i++) {
            NBTTagCompound tag = list.getCompoundTagAt(i);
            int slot = toView(tag.getByte("Slot") & 255, ender);
            if (slot >= 0) view.setInventorySlotContents(slot, NbtUtil.loadStack(tag));
        }
        view.open(viewer);
        return true;
    }

    private static EntityPlayerMP online(UUID id) {
        MinecraftServer server = HistoryKeeper.server();
        return server == null ? null : server.getPlayerList().getPlayerByUUID(id);
    }

    private static IInventory inventory(EntityPlayerMP p, String kind) {
        return kind.equals("enderchest") ? p.getInventoryEnderChest() : p.inventory;
    }

    /** Playerdata keeps armour in slots 100-103 and the off hand in 150; a live inventory has them at 36-40. */
    private static int toView(int saved, boolean ender) {
        if (ender) return saved < AdminView.SIZE ? saved : -1;
        if (saved < 36) return saved;
        if (saved >= 100 && saved < 104) return saved - 100 + 36;
        return saved == 150 ? 40 : -1;
    }

    /** -1 for view slots that do not exist in the player's inventory. */
    private static int toSaved(int view, boolean ender) {
        if (ender) return view < 27 ? view : -1;
        if (view < 36) return view;
        if (view < 40) return view - 36 + 100;
        return view == 40 ? 150 : -1;
    }

    private static void setLive(EntityPlayerMP viewer, UUID id, String kind, int slot, ItemStack st) {
        EntityPlayerMP target = online(id);
        if (target == null) { // they left while the screen was open
            Map<Integer, ItemStack> one = new HashMap<>();
            one.put(slot, st);
            saveOffline(viewer, id, kind, one);
            return;
        }
        IInventory inv = inventory(target, kind);
        if (slot >= inv.getSizeInventory()) {
            ItemHandlerHelper.giveItemToPlayer(viewer, st); // no such slot; hand it back instead of losing it
            return;
        }
        inv.setInventorySlotContents(slot, st);
        inv.markDirty();
        target.inventoryContainer.detectAndSendChanges();
    }

    /** Re-reads the file and replaces only the changed slots; keeps the previous file as .dat_hkold. */
    private static void saveOffline(EntityPlayerMP viewer, UUID id, String kind, Map<Integer, ItemStack> changes) {
        if (online(id) != null) { // they joined while the screen was open; their file would be overwritten
            changes.forEach((slot, st) -> setLive(viewer, id, kind, slot, st));
            return;
        }
        boolean ender = kind.equals("enderchest");
        String key = ender ? "EnderItems" : "Inventory";
        try {
            NBTTagCompound data = readPlayerData(id);
            if (data == null) throw new IllegalStateException("playerdata is gone");
            NBTTagList before = data.getTagList(key, 10);
            NBTTagList after = new NBTTagList();
            for (int i = 0; i < before.tagCount(); i++) {
                NBTTagCompound tag = before.getCompoundTagAt(i);
                if (!changes.containsKey(toView(tag.getByte("Slot") & 255, ender))) after.appendTag(tag);
            }
            for (Map.Entry<Integer, ItemStack> e : changes.entrySet()) {
                if (e.getValue().isEmpty()) continue;
                int slot = toSaved(e.getKey(), ender);
                if (slot < 0) {
                    ItemHandlerHelper.giveItemToPlayer(viewer, e.getValue());
                    continue;
                }
                NBTTagCompound tag = NbtUtil.saveStack(e.getValue());
                tag.setByte("Slot", (byte) slot);
                after.appendTag(tag);
            }
            data.setTag(key, after);

            Path target = file(id).toPath();
            Path tmp = target.resolveSibling(id + ".dat.hktmp");
            try (OutputStream os = Files.newOutputStream(tmp)) { CompressedStreamTools.writeCompressed(data, os); }
            Files.copy(target, target.resolveSibling(id + ".dat_hkold"), StandardCopyOption.REPLACE_EXISTING);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            HistoryKeeper.LOGGER.error("[HistoryKeeper] could not write playerdata for {}", id, e);
        }
    }

    // ---------- baubles ----------

    /**
     * Read-only look at a player's Baubles, online or offline. Reads the NBT Baubles saves with the
     * player instead of calling its API, so there is no dependency on it:
     * ForgeCaps -> "baubles:container" -> Items[] { Slot, id, Count, .. }
     *
     * @return one line per worn bauble, or null when there is no Baubles data for this player
     */
    public static List<String> openBaubles(EntityPlayerMP viewer, UUID targetId, String targetName) {
        EntityPlayerMP online = online(targetId);
        NBTTagCompound data = online != null ? online.writeToNBT(new NBTTagCompound()) : readPlayerData(targetId);
        if (data == null || !data.getCompoundTag("ForgeCaps").hasKey("baubles:container", 10)) return null;
        NBTTagList items = data.getCompoundTag("ForgeCaps").getCompoundTag("baubles:container").getTagList("Items", 10);

        AdminView view = new AdminView(targetName + " - baubles (" + (online != null ? "live" : "offline") + ", read-only)", null);
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < items.tagCount(); i++) {
            NBTTagCompound item = items.getCompoundTagAt(i);
            int slot = item.getInteger("Slot");
            if (slot >= 0 && slot < AdminView.SIZE) view.setInventorySlotContents(slot, NbtUtil.loadStack(item));
            // id and count come from the raw tag, so an item from a removed mod is still named
            lines.add(baubleSlot(slot) + ": " + Math.max(1, item.getByte("Count")) + "x " + item.getString("id"));
        }
        view.open(viewer);
        return lines;
    }

    private static final String[] BAUBLE_SLOTS = {"amulet", "ring", "ring", "belt", "head", "body", "charm"};

    private static String baubleSlot(int slot) {
        return slot >= 0 && slot < BAUBLE_SLOTS.length ? BAUBLE_SLOTS[slot] : "slot " + slot;
    }

    // ---------- raw playerdata access ----------

    private static File file(UUID id) {
        return new File(new File(HistoryKeeper.server().getWorld(0).getSaveHandler().getWorldDirectory(), "playerdata"), id + ".dat");
    }

    private static NBTTagCompound readPlayerData(UUID id) {
        if (HistoryKeeper.server() == null) return null;
        File file = file(id);
        if (!file.exists()) return null;
        try (InputStream in = Files.newInputStream(file.toPath())) {
            return CompressedStreamTools.readCompressed(in);
        } catch (Exception e) {
            HistoryKeeper.LOGGER.error("[HistoryKeeper] could not read playerdata for {}", id, e);
            return null;
        }
    }

    private OfflineInventoryView() { }
}
