package com.vulpine.historykeeper.backup;

import com.vulpine.historykeeper.Config;
import com.vulpine.historykeeper.HistoryKeeper;
import com.vulpine.historykeeper.db.Database;
import com.vulpine.historykeeper.inv.InventoryService;
import com.vulpine.historykeeper.log.CompletableRunner;
import com.vulpine.historykeeper.util.NbtUtil;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

import java.sql.PreparedStatement;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Periodic inventory and chunk snapshots plus retention purging. */
public class BackupService {
    private final Database db;
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "HistoryKeeper-Backup");
                t.setDaemon(true);
                return t;
            });
    private final AtomicLong lastInventoryBackup = new AtomicLong();
    private final AtomicLong lastChunkBackup = new AtomicLong();
    private MinecraftServer server;

    public BackupService(Database db) { this.db = db; }

    public long lastInventoryBackup() { return lastInventoryBackup.get(); }
    public long lastChunkBackup() { return lastChunkBackup.get(); }

    public void onServerStarted(MinecraftServer server) {
        this.server = server;
        Config cfg = Config.get();
        if (cfg.inventoryBackupMinutes > 0) {
            scheduler.scheduleAtFixedRate(this::backupAllInventories,
                    cfg.inventoryBackupMinutes, cfg.inventoryBackupMinutes, TimeUnit.MINUTES);
        }
        if (cfg.chunkBackupMinutes > 0) {
            scheduler.scheduleAtFixedRate(this::backupActiveChunks,
                    cfg.chunkBackupMinutes, cfg.chunkBackupMinutes, TimeUnit.MINUTES);
        }
        scheduler.scheduleAtFixedRate(this::purge, 5, 6 * 60, TimeUnit.MINUTES);
    }

    /** Must run on the server thread to read live state; schedules itself there. */
    public void backupAllInventories() {
        backupAllInventories("periodic", null);
    }

    /**
     * @param onDone reports players backed up and bytes written once every snapshot
     *               has actually been committed. Called on a background thread.
     */
    public void backupAllInventories(String reason, java.util.function.BiConsumer<Integer, Long> onDone) {
        if (server == null || !HistoryKeeper.active()) {
            if (onDone != null) onDone.accept(0, 0L);
            return;
        }
        server.execute(() -> {
            var players = server.getPlayerList().getPlayers();
            int total = players.size();
            if (total == 0) {
                lastInventoryBackup.set(System.currentTimeMillis());
                if (onDone != null) onDone.accept(0, 0L);
                return;
            }
            java.util.concurrent.atomic.AtomicInteger remaining = new java.util.concurrent.atomic.AtomicInteger(total);
            java.util.concurrent.atomic.AtomicLong bytes = new java.util.concurrent.atomic.AtomicLong();
            for (ServerPlayer sp : players) {
                InventoryService.snapshot(sp, reason, written -> {
                    bytes.addAndGet(written);
                    if (remaining.decrementAndGet() == 0) {
                        lastInventoryBackup.set(System.currentTimeMillis());
                        if (onDone != null) onDone.accept(total, bytes.get());
                    }
                });
            }
        });
    }

    public void backupActiveChunks() {
        backupActiveChunks(null);
    }

    /** @param onDone reports how many chunks were queued, on the server thread. */
    public void backupActiveChunks(java.util.function.IntConsumer onDone) {
        if (server == null || !HistoryKeeper.active()) {
            if (onDone != null) onDone.accept(0);
            return;
        }
        int radius = Math.max(0, Config.get().chunkBackupRadius);
        server.execute(() -> {
            Set<String> seen = new HashSet<>();
            int queued = 0;
            for (ServerPlayer sp : server.getPlayerList().getPlayers()) {
                ServerLevel level = sp.serverLevel();
                ChunkPos center = sp.chunkPosition();
                for (int dx = -radius; dx <= radius; dx++) {
                    for (int dz = -radius; dz <= radius; dz++) {
                        int cx = center.x + dx, cz = center.z + dz;
                        if (!seen.add(level.dimension().location() + ":" + cx + ":" + cz)) continue;
                        backupChunk(level, cx, cz, "periodic");
                        queued++;
                    }
                }
            }
            lastChunkBackup.set(System.currentTimeMillis());
            if (onDone != null) onDone.accept(queued);
        });
    }

    /** Serializes a chunk's blocks. Call on the server thread. */
    public void backupChunk(ServerLevel level, int cx, int cz, String reason) {
        if (!level.hasChunk(cx, cz)) return;
        LevelChunk chunk = level.getChunk(cx, cz);
        CompoundTag tag = serializeChunk(level, chunk);
        byte[] data = NbtUtil.toBytes(tag);
        if (data == null) return;
        String dim = level.dimension().location().toString();
        long ts = System.currentTimeMillis();
        CompletableRunner.run(() -> db.withQuiet(c -> {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + db.t("chunk_backups") +
                    " (ts,dimension,chunk_x,chunk_z,reason,data) VALUES (?,?,?,?,?,?)")) {
                ps.setLong(1, ts);
                ps.setString(2, dim);
                ps.setInt(3, cx);
                ps.setInt(4, cz);
                ps.setString(5, reason);
                ps.setBytes(6, data);
                ps.executeUpdate();
            }
            return null;
        }, null));
    }

    private CompoundTag serializeChunk(ServerLevel level, LevelChunk chunk) {
        CompoundTag root = new CompoundTag();
        ListTag blocks = new ListTag();
        int minY = level.getMinBuildHeight();
        int maxY = level.getMaxBuildHeight();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int baseX = chunk.getPos().getMinBlockX();
        int baseZ = chunk.getPos().getMinBlockZ();
        // Palette form: one entry per distinct state plus a flat index array. A chunk with
        // ~98k blocks used to produce ~98k CompoundTags; now it is a handful of tags and
        // one int array, which is both far faster and far smaller in the database.
        java.util.LinkedHashMap<BlockState, Integer> palette = new java.util.LinkedHashMap<>();
        java.util.List<Integer> indices = new java.util.ArrayList<>();
        // Index 0 is always air so empty space costs one int and compresses away.
        palette.put(net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), 0);

        for (int y = minY; y < maxY; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    pos.set(baseX + x, y, baseZ + z);
                    BlockState state = chunk.getBlockState(pos);
                    Integer id = palette.get(state);
                    if (id == null) {
                        id = palette.size();
                        palette.put(state, id);
                    }
                    indices.add(id);
                    if (state.isAir()) continue;
                    var be = chunk.getBlockEntity(pos);
                    if (be != null) {
                        CompoundTag b = new CompoundTag();
                        b.putInt("x", x);
                        b.putInt("y", y);
                        b.putInt("z", z);
                        try {
                            b.put("be", be.saveWithoutMetadata(level.registryAccess()));
                            blocks.add(b);
                        } catch (Exception ignored) { }
                    }
                }
            }
        }
        ListTag paletteTag = new ListTag();
        for (BlockState state : palette.keySet()) paletteTag.add(net.minecraft.nbt.NbtUtils.writeBlockState(state));
        int[] flat = new int[indices.size()];
        for (int i = 0; i < flat.length; i++) flat[i] = indices.get(i);

        root.put("Palette", paletteTag);
        root.putIntArray("Data", flat);
        root.put("BlockEntities", blocks);
        root.putInt("MinY", minY);
        root.putInt("MaxY", maxY);
        return root;
    }

    /** Deletes rows older than purge_days. @return number of rows removed. */
    public long purge() {
        return purge(Config.get().purgeDays);
    }

    /**
     * Deletes every record older than the given number of days.
     *
     * @param days age threshold; 0 or less does nothing
     * @return number of rows removed
     */
    public long purge(int days) {
        if (days <= 0 || !HistoryKeeper.active()) return 0L;
        long cutoff = System.currentTimeMillis() - days * 86_400_000L;
        // A single unbounded DELETE against a multi-GB table holds a write lock for
        // minutes and stalls every logger thread. Delete in small slices instead,
        // yielding between them so normal writes keep flowing.
        final int slice = 10_000;
        long totalDeleted = 0;
        // inv_backups is included because the gzipped item blobs are usually the
        // biggest consumer of disk space by far.
        for (String table : new String[]{"actions", "blocks", "container_tx",
                                         "chunk_backups", "rollbacks", "inv_backups"}) {
            String sql = db.isMysql()
                    ? "DELETE FROM " + db.t(table) + " WHERE ts<? LIMIT " + slice
                    : "DELETE FROM " + db.t(table) + " WHERE id IN (SELECT id FROM " + db.t(table) +
                      " WHERE ts<? LIMIT " + slice + ")";
            while (HistoryKeeper.active()) {
                Integer deleted = db.withQuiet(c -> {
                    try (PreparedStatement ps = c.prepareStatement(sql)) {
                        ps.setLong(1, cutoff);
                        return ps.executeUpdate();
                    }
                }, 0);
                totalDeleted += deleted == null ? 0 : deleted;
                if (deleted == null || deleted < slice) break;
                try { Thread.sleep(50); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return totalDeleted;
                }
            }
        }
        if (totalDeleted > 0) {
            HistoryKeeper.LOGGER.info("[HistoryKeeper] purged {} record(s) older than {} day(s)", totalDeleted, days);
        }
        return totalDeleted;
    }

    public void shutdown() {
        scheduler.shutdownNow();
    }
}
