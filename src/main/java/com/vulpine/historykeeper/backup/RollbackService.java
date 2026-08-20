package com.vulpine.historykeeper.backup;

import com.vulpine.historykeeper.HistoryKeeper;
import com.vulpine.historykeeper.db.Database;
import com.vulpine.historykeeper.log.CompletableRunner;
import com.vulpine.historykeeper.util.BlockUtil;
import com.vulpine.historykeeper.util.NbtUtil;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Rollback of logged block changes in an area/time window, and restore of chunk snapshots.
 * Every operation stores undo data so /hk undo can revert it.
 */
public final class RollbackService {

    private record Change(long id, String dim, int x, int y, int z, String action,
                          String oldState, String newState, byte[] oldNbt) { }

    /**
     * Rolls back logged block changes near a position.
     *
     * @param seconds time window, only changes newer than now-seconds are reverted
     * @param actor   optional player name filter (null = everyone)
     */
    public static void rollbackArea(ServerLevel level, BlockPos center, int radius, long seconds,
                                    String actor, String operator, Consumer<String> feedback) {
        Database db = HistoryKeeper.db();
        if (db == null) { feedback.accept("Database is not available."); return; }
        String dim = BlockUtil.dimKey(level);
        long cutoff = System.currentTimeMillis() - seconds * 1000L;
        int minX = center.getX() - radius, maxX = center.getX() + radius;
        int minZ = center.getZ() - radius, maxZ = center.getZ() + radius;

        CompletableRunner.run(() -> {
            List<Change> changes = db.withQuiet(c -> {
                List<Change> out = new ArrayList<>();
                String sql = "SELECT id,dimension,x,y,z,action,old_state,new_state,old_nbt FROM " + db.t("blocks") +
                        " WHERE dimension=? AND ts>=? AND rolled_back=0 AND x BETWEEN ? AND ? AND z BETWEEN ? AND ?" +
                        (actor == null ? "" : " AND LOWER(actor)=?") +
                        " ORDER BY ts DESC";
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    ps.setString(1, dim);
                    ps.setLong(2, cutoff);
                    ps.setInt(3, minX); ps.setInt(4, maxX);
                    ps.setInt(5, minZ); ps.setInt(6, maxZ);
                    if (actor != null) ps.setString(7, actor.toLowerCase(java.util.Locale.ROOT));
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            out.add(new Change(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getInt(4),
                                    rs.getInt(5), rs.getString(6), rs.getString(7), rs.getString(8), rs.getBytes(9)));
                        }
                    }
                }
                return out;
            }, List.of());

            if (changes.isEmpty()) { feedback.accept("Nothing to roll back."); return; }

            var server = HistoryKeeper.server();
            if (server == null) return;
            server.execute(() -> {
                ListTag undo = new ListTag();
                int applied = 0;
                for (Change ch : changes) {
                    BlockPos pos = new BlockPos(ch.x(), ch.y(), ch.z());
                    BlockState current = level.getBlockState(pos);
                    CompoundTag u = new CompoundTag();
                    u.putInt("x", ch.x()); u.putInt("y", ch.y()); u.putInt("z", ch.z());
                    u.put("s", NbtUtils.writeBlockState(current));
                    BlockEntity be = level.getBlockEntity(pos);
                    if (be != null) {
                        try { u.put("be", be.saveWithoutMetadata(level.registryAccess())); } catch (Exception ignored) { }
                    }
                    undo.add(u);

                    if (applyRevert(level, pos, ch)) applied++;
                }
                CompoundTag undoRoot = new CompoundTag();
                undoRoot.put("Blocks", undo);
                undoRoot.putString("Dim", dim);

                List<Long> ids = changes.stream().map(Change::id).toList();
                int finalApplied = applied;
                CompletableRunner.run(() -> {
                    markRolledBack(db, ids, true);
                    recordRollback(db, operator, "area", "radius=" + radius + " seconds=" + seconds +
                            (actor == null ? "" : " actor=" + actor), finalApplied, NbtUtil.toBytes(undoRoot));
                });
                feedback.accept("Rolled back " + applied + " block change(s).");
            });
        });
    }

    private static boolean applyRevert(ServerLevel level, BlockPos pos, Change ch) {
        try {
            if ("place".equals(ch.action())) {
                BlockState old = BlockUtil.deserialize(level, ch.oldState());
                level.setBlock(pos, old == null ? Blocks.AIR.defaultBlockState() : old, Block.UPDATE_ALL);
            } else { // break, explode, flow -> put the old block back
                BlockState old = BlockUtil.deserialize(level, ch.oldState());
                if (old == null) return false;
                level.setBlock(pos, old, Block.UPDATE_ALL);
                CompoundTag nbt = NbtUtil.fromBytes(ch.oldNbt());
                if (nbt != null) {
                    BlockEntity be = level.getBlockEntity(pos);
                    if (be != null) {
                        nbt.putInt("x", pos.getX()); nbt.putInt("y", pos.getY()); nbt.putInt("z", pos.getZ());
                        be.loadWithComponents(nbt, level.registryAccess());
                        be.setChanged();
                    }
                }
            }
            return true;
        } catch (Exception e) {
            HistoryKeeper.LOGGER.error("[HistoryKeeper] failed reverting {}", pos, e);
            return false;
        }
    }

    /** Restores a stored chunk snapshot. backupNumber 1 = most recent. */
    public static void restoreChunk(ServerLevel level, int cx, int cz, int backupNumber,
                                    String operator, Consumer<String> feedback) {
        Database db = HistoryKeeper.db();
        if (db == null) { feedback.accept("Database is not available."); return; }
        String dim = BlockUtil.dimKey(level);

        CompletableRunner.run(() -> {
            byte[] data = db.withQuiet(c -> {
                try (PreparedStatement ps = c.prepareStatement("SELECT data FROM " + db.t("chunk_backups") +
                        " WHERE dimension=? AND chunk_x=? AND chunk_z=? ORDER BY ts DESC LIMIT 1 OFFSET ?")) {
                    ps.setString(1, dim); ps.setInt(2, cx); ps.setInt(3, cz);
                    ps.setInt(4, Math.max(0, backupNumber - 1));
                    try (ResultSet rs = ps.executeQuery()) { if (rs.next()) return rs.getBytes(1); }
                }
                return null;
            }, null);
            CompoundTag tag = NbtUtil.fromBytes(data);
            if (tag == null) { feedback.accept("No backup #" + backupNumber + " for chunk " + cx + ", " + cz + "."); return; }

            var server = HistoryKeeper.server();
            if (server == null) return;
            server.execute(() -> {
                // snapshot current state first so this restore can be undone
                HistoryKeeper.backups().backupChunk(level, cx, cz, "pre_rollback");
                int baseX = cx << 4, baseZ = cz << 4;
                int minY = level.getMinBuildHeight(), maxY = level.getMaxBuildHeight();
                for (int x = 0; x < 16; x++)
                    for (int z = 0; z < 16; z++)
                        for (int y = minY; y < maxY; y++)
                            level.setBlock(new BlockPos(baseX + x, y, baseZ + z),
                                    Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);

                ListTag blocks = tag.getList("Blocks", 10);
                int placed = 0;
                for (int i = 0; i < blocks.size(); i++) {
                    CompoundTag b = blocks.getCompound(i);
                    BlockPos pos = new BlockPos(baseX + b.getInt("x"), b.getInt("y"), baseZ + b.getInt("z"));
                    BlockState state = NbtUtils.readBlockState(
                            level.holderLookup(net.minecraft.core.registries.Registries.BLOCK), b.getCompound("s"));
                    level.setBlock(pos, state, Block.UPDATE_ALL);
                    if (b.contains("be")) {
                        BlockEntity be = level.getBlockEntity(pos);
                        if (be != null) {
                            CompoundTag beTag = b.getCompound("be").copy();
                            beTag.putInt("x", pos.getX()); beTag.putInt("y", pos.getY()); beTag.putInt("z", pos.getZ());
                            try { be.loadWithComponents(beTag, level.registryAccess()); be.setChanged(); }
                            catch (Exception ignored) { }
                        }
                    }
                    placed++;
                }
                int finalPlaced = placed;
                CompletableRunner.run(() -> recordRollback(db, operator, "chunk",
                        "chunk=" + cx + "," + cz + " backup=" + backupNumber, finalPlaced, null));
                feedback.accept("Restored chunk " + cx + ", " + cz + " (" + placed + " blocks).");
            });
        });
    }

    /** Reverts the most recent non-undone rollback operation. */
    public static void undo(ServerLevel level, String operator, Consumer<String> feedback) {
        Database db = HistoryKeeper.db();
        if (db == null) { feedback.accept("Database is not available."); return; }

        CompletableRunner.run(() -> {
            long[] idHolder = new long[1];
            byte[] data = db.withQuiet(c -> {
                try (PreparedStatement ps = c.prepareStatement("SELECT id,undo_data FROM " + db.t("rollbacks") +
                        " WHERE undone=0 AND undo_data IS NOT NULL ORDER BY ts DESC LIMIT 1")) {
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) { idHolder[0] = rs.getLong(1); return rs.getBytes(2); }
                    }
                }
                return null;
            }, null);
            CompoundTag tag = NbtUtil.fromBytes(data);
            if (tag == null) { feedback.accept("Nothing to undo."); return; }

            var server = HistoryKeeper.server();
            if (server == null) return;
            server.execute(() -> {
                ListTag blocks = tag.getList("Blocks", 10);
                int n = 0;
                for (int i = 0; i < blocks.size(); i++) {
                    CompoundTag b = blocks.getCompound(i);
                    BlockPos pos = new BlockPos(b.getInt("x"), b.getInt("y"), b.getInt("z"));
                    BlockState state = NbtUtils.readBlockState(
                            level.holderLookup(net.minecraft.core.registries.Registries.BLOCK), b.getCompound("s"));
                    level.setBlock(pos, state, Block.UPDATE_ALL);
                    if (b.contains("be")) {
                        BlockEntity be = level.getBlockEntity(pos);
                        if (be != null) {
                            CompoundTag beTag = b.getCompound("be").copy();
                            beTag.putInt("x", pos.getX()); beTag.putInt("y", pos.getY()); beTag.putInt("z", pos.getZ());
                            try { be.loadWithComponents(beTag, level.registryAccess()); be.setChanged(); }
                            catch (Exception ignored) { }
                        }
                    }
                    n++;
                }
                CompletableRunner.run(() -> db.withQuiet(c -> {
                    try (PreparedStatement ps = c.prepareStatement("UPDATE " + db.t("rollbacks") +
                            " SET undone=1 WHERE id=?")) {
                        ps.setLong(1, idHolder[0]);
                        ps.executeUpdate();
                    }
                    return null;
                }, null));
                feedback.accept("Undid last rollback (" + n + " blocks).");
            });
        });
    }

    private static void markRolledBack(Database db, List<Long> ids, boolean value) {
        if (ids.isEmpty()) return;
        db.withQuiet(c -> {
            try (PreparedStatement ps = c.prepareStatement("UPDATE " + db.t("blocks") +
                    " SET rolled_back=? WHERE id=?")) {
                for (Long id : ids) {
                    ps.setInt(1, value ? 1 : 0);
                    ps.setLong(2, id);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            return null;
        }, null);
    }

    private static void recordRollback(Database db, String operator, String kind, String params,
                                       int affected, byte[] undoData) {
        db.withQuiet(c -> {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + db.t("rollbacks") +
                    " (ts,operator,kind,params,affected,undo_data) VALUES (?,?,?,?,?,?)")) {
                ps.setLong(1, System.currentTimeMillis());
                ps.setString(2, operator);
                ps.setString(3, kind);
                ps.setString(4, params);
                ps.setInt(5, affected);
                ps.setBytes(6, undoData);
                ps.executeUpdate();
            }
            return null;
        }, null);
    }

    private RollbackService() { }
}
