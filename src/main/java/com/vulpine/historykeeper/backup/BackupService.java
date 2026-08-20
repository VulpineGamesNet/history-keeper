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
        if (server == null || !HistoryKeeper.active()) return;
        server.execute(() -> {
            for (ServerPlayer sp : server.getPlayerList().getPlayers()) {
                InventoryService.snapshot(sp, "periodic");
            }
            lastInventoryBackup.set(System.currentTimeMillis());
        });
    }

    public void backupActiveChunks() {
        if (server == null || !HistoryKeeper.active()) return;
        int radius = Math.max(0, Config.get().chunkBackupRadius);
        server.execute(() -> {
            Set<String> seen = new HashSet<>();
            for (ServerPlayer sp : server.getPlayerList().getPlayers()) {
                ServerLevel level = sp.serverLevel();
                ChunkPos center = sp.chunkPosition();
                for (int dx = -radius; dx <= radius; dx++) {
                    for (int dz = -radius; dz <= radius; dz++) {
                        int cx = center.x + dx, cz = center.z + dz;
                        if (!seen.add(level.dimension().location() + ":" + cx + ":" + cz)) continue;
                        backupChunk(level, cx, cz, "periodic");
                    }
                }
            }
            lastChunkBackup.set(System.currentTimeMillis());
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
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                for (int y = minY; y < maxY; y++) {
                    pos.set(baseX + x, y, baseZ + z);
                    BlockState state = chunk.getBlockState(pos);
                    if (state.isAir()) continue;
                    CompoundTag b = new CompoundTag();
                    b.putInt("x", x);
                    b.putInt("y", y);
                    b.putInt("z", z);
                    b.put("s", net.minecraft.nbt.NbtUtils.writeBlockState(state));
                    var be = chunk.getBlockEntity(pos);
                    if (be != null) {
                        try { b.put("be", be.saveWithoutMetadata(level.registryAccess())); }
                        catch (Exception ignored) { }
                    }
                    blocks.add(b);
                }
            }
        }
        root.put("Blocks", blocks);
        root.putInt("MinY", minY);
        return root;
    }

    /** Deletes rows older than purge_days. */
    public void purge() {
        int days = Config.get().purgeDays;
        if (days <= 0 || !HistoryKeeper.active()) return;
        long cutoff = System.currentTimeMillis() - days * 86_400_000L;
        db.withQuiet(c -> {
            for (String table : new String[]{"actions", "blocks", "container_tx", "chunk_backups", "rollbacks"}) {
                try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + db.t(table) + " WHERE ts<?")) {
                    ps.setLong(1, cutoff);
                    ps.executeUpdate();
                }
            }
            return null;
        }, null);
    }

    public void shutdown() {
        scheduler.shutdownNow();
    }
}
