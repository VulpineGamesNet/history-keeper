package com.vulpine.historykeeper.inv;

import com.vulpine.historykeeper.Config;
import com.vulpine.historykeeper.HistoryKeeper;
import com.vulpine.historykeeper.db.Database;
import com.vulpine.historykeeper.log.CompletableRunner;
import com.vulpine.historykeeper.util.NbtUtil;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.inventory.IInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongConsumer;

/** Snapshot, list and restore player inventories and ender chests. */
public final class InventoryService {

    public static final class BackupInfo {
        public final long ts;
        public final String reason;
        BackupInfo(long ts, String reason) { this.ts = ts; this.reason = reason; }
    }

    // ---------- capture ----------

    /** @param onStored gets the bytes written once both blobs are committed, on a background thread; may be null. */
    public static void snapshot(EntityPlayerMP sp, String reason, LongConsumer onStored) {
        Database db = HistoryKeeper.db();
        if (db == null) {
            if (onStored != null) onStored.accept(0L);
            return;
        }
        NBTTagCompound inv = save(sp.inventory);
        NBTTagCompound ec = save(sp.getInventoryEnderChest());
        String uuid = sp.getUniqueID().toString();
        String name = sp.getGameProfile().getName();
        long ts = System.currentTimeMillis();
        CompletableRunner.run(() -> {
            long bytes = store(db, uuid, name, "inventory", reason, ts, inv)
                    + store(db, uuid, name, "enderchest", reason, ts, ec);
            prune(db, uuid);
            if (onStored != null) onStored.accept(bytes);
        });
    }

    /** @return bytes written, or 0 on failure. */
    private static long store(Database db, String uuid, String name, String kind, String reason, long ts, NBTTagCompound tag) {
        byte[] data = NbtUtil.toBytes(tag);
        if (data == null) return 0L;
        return db.withQuiet(c -> {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + db.t("inv_backups") +
                    " (ts,player_uuid,player_name,kind,reason,data) VALUES (?,?,?,?,?,?)")) {
                ps.setLong(1, ts);
                ps.setString(2, uuid);
                ps.setString(3, name);
                ps.setString(4, kind);
                ps.setString(5, reason);
                ps.setBytes(6, data);
                ps.executeUpdate();
            }
            return (long) data.length;
        }, 0L);
    }

    private static void prune(Database db, String uuid) {
        int max = Config.get().maxInventoryBackups;
        if (max <= 0) return;
        db.withQuiet(c -> {
            for (String kind : new String[]{"inventory", "enderchest"}) {
                long cutoffId;
                try (PreparedStatement ps = c.prepareStatement("SELECT id FROM " + db.t("inv_backups") +
                        " WHERE player_uuid=? AND kind=? ORDER BY ts DESC LIMIT 1 OFFSET ?")) {
                    ps.setString(1, uuid);
                    ps.setString(2, kind);
                    ps.setInt(3, max);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) continue;
                        cutoffId = rs.getLong(1);
                    }
                }
                // Only now that the lookup is closed: SQLite refuses to write from an open read
                // when another thread has written since it began.
                try (PreparedStatement del = c.prepareStatement("DELETE FROM " + db.t("inv_backups") +
                        " WHERE player_uuid=? AND kind=? AND id<=?")) {
                    del.setString(1, uuid);
                    del.setString(2, kind);
                    del.setLong(3, cutoffId);
                    del.executeUpdate();
                }
            }
            return null;
        }, null);
    }

    // ---------- query ----------

    public static List<BackupInfo> list(UUID player, String kind, int limit) {
        Database db = HistoryKeeper.db();
        if (db == null) return Collections.emptyList();
        return db.withQuiet(c -> {
            List<BackupInfo> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT ts,reason FROM " + db.t("inv_backups") +
                    " WHERE player_uuid=? AND kind=? ORDER BY ts DESC LIMIT ?")) {
                ps.setString(1, player.toString());
                ps.setString(2, kind);
                ps.setInt(3, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) out.add(new BackupInfo(rs.getLong(1), rs.getString(2)));
                }
            }
            return out;
        }, Collections.emptyList());
    }

    /** Loads a snapshot; index 1 = most recent. Reads the database, so not for the server thread. */
    public static NBTTagCompound load(UUID player, String kind, int index) {
        Database db = HistoryKeeper.db();
        if (db == null) return null;
        return NbtUtil.fromBytes(db.withQuiet(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT data FROM " + db.t("inv_backups") +
                    " WHERE player_uuid=? AND kind=? ORDER BY ts DESC LIMIT 1 OFFSET ?")) {
                ps.setString(1, player.toString());
                ps.setString(2, kind);
                ps.setInt(3, Math.max(0, index - 1));
                try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getBytes(1) : null; }
            }
        }, null));
    }

    // ---------- (de)serialization ----------

    private static NBTTagCompound save(IInventory inv) {
        NBTTagCompound root = new NBTTagCompound();
        NBTTagList items = new NBTTagList();
        for (int i = 0; i < inv.getSizeInventory(); i++) {
            ItemStack st = inv.getStackInSlot(i);
            if (st.isEmpty()) continue;
            NBTTagCompound slot = NbtUtil.saveStack(st);
            slot.setInteger("HKSlot", i);
            items.appendTag(slot);
        }
        root.setTag("Items", items);
        root.setInteger("Size", inv.getSizeInventory());
        return root;
    }

    static Map<Integer, ItemStack> decode(NBTTagCompound snapshot) {
        Map<Integer, ItemStack> out = new HashMap<>();
        NBTTagList items = snapshot.getTagList("Items", 10);
        for (int i = 0; i < items.tagCount(); i++) {
            NBTTagCompound slot = items.getCompoundTagAt(i);
            out.put(slot.getInteger("HKSlot"), NbtUtil.loadStack(slot));
        }
        return out;
    }

    /** Puts a loaded snapshot onto a live player, taking a safety snapshot first. Server thread only. */
    public static void restore(EntityPlayerMP target, String kind, NBTTagCompound snapshot) {
        // Decode everything before touching the live inventory, so an unreadable snapshot
        // can never leave the player with an emptied one.
        Map<Integer, ItemStack> items = decode(snapshot);
        snapshot(target, "pre_restore", null);
        IInventory dest = kind.equals("enderchest") ? target.getInventoryEnderChest() : target.inventory;
        dest.clear();
        items.forEach((slot, st) -> {
            if (slot >= 0 && slot < dest.getSizeInventory()) dest.setInventorySlotContents(slot, st);
        });
        dest.markDirty();
        target.inventoryContainer.detectAndSendChanges();
    }

    private InventoryService() { }
}
