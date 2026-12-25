package com.vulpine.historykeeper.inv;

import com.vulpine.historykeeper.Config;
import com.vulpine.historykeeper.HistoryKeeper;
import com.vulpine.historykeeper.db.Database;
import com.vulpine.historykeeper.log.CompletableRunner;
import com.vulpine.historykeeper.log.PlayerIndex;
import com.vulpine.historykeeper.util.NbtUtil;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.Container;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Snapshot, list and restore player inventories / ender chests. */
public final class InventoryService {

    public record BackupInfo(long id, long ts, String kind, String reason) { }

    // ---------- capture ----------

    public static void snapshot(ServerPlayer sp, String reason) {
        snapshot(sp, reason, null);
    }

    /**
     * @param onStored run once both blobs are committed, with the bytes written.
     *                 Called on a background thread.
     */
    public static void snapshot(ServerPlayer sp, String reason, java.util.function.LongConsumer onStored) {
        Database db = HistoryKeeper.db();
        if (db == null) {
            if (onStored != null) onStored.accept(0L);
            return;
        }
        HolderLookup.Provider lookup = sp.registryAccess();
        CompoundTag inv = saveContainerAsTag(sp.getInventory(), lookup);
        CompoundTag ec = saveContainerAsTag(sp.getEnderChestInventory(), lookup);
        String uuid = sp.getUUID().toString();
        String name = sp.getGameProfile().getName();
        long ts = System.currentTimeMillis();

        CompletableRunner.run(() -> {
            long bytes = store(db, uuid, name, "inventory", reason, ts, inv);
            bytes += store(db, uuid, name, "enderchest", reason, ts, ec);
            prune(db, uuid);
            if (onStored != null) onStored.accept(bytes);
        });
    }

    /** @return bytes written, or 0 on failure. */
    private static long store(Database db, String uuid, String name, String kind, String reason,
                              long ts, CompoundTag tag) {
        byte[] data = NbtUtil.toBytes(tag);
        if (data == null) return 0L;
        Boolean ok = db.withQuiet(c -> {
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
            return Boolean.TRUE;
        }, Boolean.FALSE);
        return Boolean.TRUE.equals(ok) ? data.length : 0L;
    }

    private static void prune(Database db, String uuid) {
        int max = Config.get().maxInventoryBackups;
        if (max <= 0) return;
        db.withQuiet(c -> {
            for (String kind : List.of("inventory", "enderchest")) {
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
        if (db == null) return List.of();
        return db.withQuiet(c -> {
            List<BackupInfo> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT id,ts,kind,reason FROM " + db.t("inv_backups") +
                    " WHERE player_uuid=? AND kind=? ORDER BY ts DESC LIMIT ?")) {
                ps.setString(1, player.toString());
                ps.setString(2, kind);
                ps.setInt(3, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) out.add(new BackupInfo(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4)));
                }
            }
            return out;
        }, List.of());
    }

    /** Loads a snapshot; index 1 = most recent. */
    public static CompoundTag load(UUID player, String kind, int index) {
        Database db = HistoryKeeper.db();
        if (db == null) return null;
        byte[] data = db.withQuiet(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT data FROM " + db.t("inv_backups") +
                    " WHERE player_uuid=? AND kind=? ORDER BY ts DESC LIMIT 1 OFFSET ?")) {
                ps.setString(1, player.toString());
                ps.setString(2, kind);
                ps.setInt(3, Math.max(0, index - 1));
                try (ResultSet rs = ps.executeQuery()) { if (rs.next()) return rs.getBytes(1); }
            }
            return null;
        }, null);
        return NbtUtil.fromBytes(data);
    }

    // ---------- (de)serialization ----------

    public static CompoundTag saveContainerAsTag(Container container, HolderLookup.Provider lookup) {
        CompoundTag root = new CompoundTag();
        ListTag items = new ListTag();
        for (int i = 0; i < container.getContainerSize(); i++) {
            ItemStack st = container.getItem(i);
            if (st.isEmpty()) continue;
            CompoundTag slot = NbtUtil.saveStack(st, lookup);
            slot.putInt("HKSlot", i);
            items.add(slot);
        }
        root.put("Items", items);
        root.putInt("Size", container.getContainerSize());
        return root;
    }

    public static SimpleContainer toContainer(CompoundTag tag, HolderLookup.Provider lookup, int minSize) {
        int size = tag == null ? minSize : Math.max(minSize, tag.getInt("Size"));
        SimpleContainer c = new SimpleContainer(size);
        if (tag == null) return c;
        ListTag items = tag.getList("Items", 10);
        for (int i = 0; i < items.size(); i++) {
            CompoundTag slot = items.getCompound(i);
            int index = slot.getInt("HKSlot");
            ItemStack st = NbtUtil.loadStack(slot, lookup);
            if (index >= 0 && index < c.getContainerSize()) c.setItem(index, st);
        }
        return c;
    }

    /** Restores a snapshot onto a live player, taking a safety snapshot first. */
    public static boolean restore(ServerPlayer target, String kind, int index) {
        CompoundTag tag = load(target.getUUID(), kind, index);
        if (tag == null) return false;
        ListTag items = tag.getList("Items", 10);
        HolderLookup.Provider lookup = target.registryAccess();
        // Decode everything BEFORE touching the live inventory, so a corrupt or
        // unreadable snapshot can never leave the player with an emptied inventory.
        java.util.Map<Integer, ItemStack> decoded = new java.util.HashMap<>();
        for (int i = 0; i < items.size(); i++) {
            CompoundTag slot = items.getCompound(i);
            decoded.put(slot.getInt("HKSlot"), NbtUtil.loadStack(slot, lookup));
        }
        snapshot(target, "pre_restore");
        Container dest = kind.equals("enderchest") ? target.getEnderChestInventory() : target.getInventory();
        dest.clearContent();
        decoded.forEach((slot, st) -> {
            if (slot >= 0 && slot < dest.getContainerSize()) dest.setItem(slot, st);
        });
        dest.setChanged();
        if (dest instanceof Inventory) target.containerMenu.broadcastChanges();
        return true;
    }

    private InventoryService() { }
}
