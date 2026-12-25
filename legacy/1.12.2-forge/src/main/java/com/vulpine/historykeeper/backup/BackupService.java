package com.vulpine.historykeeper.backup;

import com.vulpine.historykeeper.Config;
import com.vulpine.historykeeper.HistoryKeeper;
import com.vulpine.historykeeper.db.Database;
import com.vulpine.historykeeper.inv.InventoryService;
import com.vulpine.historykeeper.log.CompletableRunner;
import com.vulpine.historykeeper.util.BlockUtil;
import com.vulpine.historykeeper.util.NbtUtil;
import com.vulpine.historykeeper.util.Ticker;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.init.Blocks;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTUtil;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;

import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.IntConsumer;

/** Periodic inventory and chunk snapshots plus retention purging. */
public class BackupService {
    private final Database db;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "HistoryKeeper-Backup");
        t.setDaemon(true);
        return t;
    });
    private final AtomicLong lastInventoryBackup = new AtomicLong();
    private final AtomicLong lastChunkBackup = new AtomicLong();
    private volatile MinecraftServer server;

    public BackupService(Database db) { this.db = db; }

    public long lastInventoryBackup() { return lastInventoryBackup.get(); }
    public long lastChunkBackup() { return lastChunkBackup.get(); }

    public void onServerStarted(MinecraftServer server) {
        this.server = server;
        Config cfg = Config.get();
        if (cfg.inventoryBackupMinutes > 0) {
            scheduler.scheduleAtFixedRate(() -> backupAllInventories("periodic", (n, b) -> { }),
                    cfg.inventoryBackupMinutes, cfg.inventoryBackupMinutes, TimeUnit.MINUTES);
        }
        if (cfg.chunkBackupMinutes > 0) {
            scheduler.scheduleAtFixedRate(() -> backupActiveChunks("periodic", n -> { }),
                    cfg.chunkBackupMinutes, cfg.chunkBackupMinutes, TimeUnit.MINUTES);
        }
        scheduler.scheduleAtFixedRate(() -> purge(Config.get().purgeDays), 5, 6 * 60, TimeUnit.MINUTES);
    }

    /** @param onDone reports players backed up and bytes written once all of it is committed. */
    public void backupAllInventories(String reason, BiConsumer<Integer, Long> onDone) {
        if (server == null || !HistoryKeeper.active()) { onDone.accept(0, 0L); return; }
        server.addScheduledTask(() -> {
            List<EntityPlayerMP> players = new ArrayList<>(server.getPlayerList().getPlayers());
            if (players.isEmpty()) {
                lastInventoryBackup.set(System.currentTimeMillis());
                onDone.accept(0, 0L);
                return;
            }
            AtomicInteger remaining = new AtomicInteger(players.size());
            AtomicLong bytes = new AtomicLong();
            for (EntityPlayerMP sp : players) {
                InventoryService.snapshot(sp, reason, written -> {
                    bytes.addAndGet(written);
                    if (remaining.decrementAndGet() > 0) return;
                    lastInventoryBackup.set(System.currentTimeMillis());
                    onDone.accept(players.size(), bytes.get());
                });
            }
        });
    }

    /** One chunk per tick. @param onDone reports how many chunks were saved. */
    public void backupActiveChunks(String reason, IntConsumer onDone) {
        if (server == null || !HistoryKeeper.active()) { onDone.accept(0); return; }
        int radius = Math.max(0, Config.get().chunkBackupRadius);
        server.addScheduledTask(() -> {
            Set<Chunk> chunks = new HashSet<>();
            for (EntityPlayerMP sp : server.getPlayerList().getPlayers()) {
                for (int x = sp.chunkCoordX - radius; x <= sp.chunkCoordX + radius; x++) {
                    for (int z = sp.chunkCoordZ - radius; z <= sp.chunkCoordZ + radius; z++) {
                        Chunk chunk = sp.getServerWorld().getChunkProvider().getLoadedChunk(x, z);
                        if (chunk != null) chunks.add(chunk);
                    }
                }
            }
            for (Chunk chunk : chunks) Ticker.next(() -> backupChunk(chunk, reason));
            Ticker.next(() -> {
                lastChunkBackup.set(System.currentTimeMillis());
                onDone.accept(chunks.size());
            });
        });
    }

    private void backupChunk(Chunk chunk, String reason) {
        NBTTagCompound tag = serialize(chunk);
        String dim = BlockUtil.dimKey((WorldServer) chunk.getWorld());
        long ts = System.currentTimeMillis();
        CompletableRunner.run(() -> db.withQuiet(c -> {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + db.t("chunk_backups") +
                    " (ts,dimension,chunk_x,chunk_z,reason,data) VALUES (?,?,?,?,?,?)")) {
                ps.setLong(1, ts);
                ps.setString(2, dim);
                ps.setInt(3, chunk.x);
                ps.setInt(4, chunk.z);
                ps.setString(5, reason);
                ps.setBytes(6, NbtUtil.toBytes(tag));
                ps.executeUpdate();
            }
            return null;
        }, null));
    }

    /** One entry per distinct block state plus an index per position, y first, then z, then x. */
    private static NBTTagCompound serialize(Chunk chunk) {
        Map<IBlockState, Integer> palette = new LinkedHashMap<>();
        palette.put(Blocks.AIR.getDefaultState(), 0);
        int[] data = new int[256 * 256];
        for (int i = 0; i < data.length; i++) {
            IBlockState state = chunk.getBlockState(i % 16, i / 256, i % 256 / 16);
            Integer id = palette.get(state);
            if (id == null) palette.put(state, id = palette.size());
            data[i] = id;
        }
        NBTTagList paletteTag = new NBTTagList();
        for (IBlockState state : palette.keySet()) paletteTag.appendTag(NBTUtil.writeBlockState(new NBTTagCompound(), state));
        NBTTagList tiles = new NBTTagList();
        for (Map.Entry<BlockPos, TileEntity> e : chunk.getTileEntityMap().entrySet()) {
            NBTTagCompound t = new NBTTagCompound();
            t.setInteger("x", e.getKey().getX() & 15);
            t.setInteger("y", e.getKey().getY());
            t.setInteger("z", e.getKey().getZ() & 15);
            try {
                t.setTag("be", e.getValue().writeToNBT(new NBTTagCompound()));
                tiles.appendTag(t);
            } catch (RuntimeException ignored) { } // a mod's broken block entity must not cost the whole chunk
        }
        NBTTagCompound root = new NBTTagCompound();
        root.setTag("Palette", paletteTag);
        root.setIntArray("Data", data);
        root.setTag("BlockEntities", tiles);
        root.setInteger("MinY", 0);
        root.setInteger("MaxY", 256);
        return root;
    }

    /**
     * Deletes every record older than the given number of days; 0 or less does nothing.
     *
     * A single unbounded DELETE against a multi-GB table holds a write lock for minutes and stalls
     * the writer, so this goes in small slices and yields between them.
     *
     * @return number of rows removed
     */
    public long purge(int days) {
        if (days <= 0 || !HistoryKeeper.active()) return 0L;
        long cutoff = System.currentTimeMillis() - days * 86_400_000L;
        final int slice = 10_000;
        long total = 0;
        for (String table : new String[]{"actions", "blocks", "container_tx", "chunk_backups", "rollbacks", "inv_backups"}) {
            String sql = db.isMysql()
                    ? "DELETE FROM " + db.t(table) + " WHERE ts<? LIMIT " + slice
                    : "DELETE FROM " + db.t(table) + " WHERE id IN (SELECT id FROM " + db.t(table) + " WHERE ts<? LIMIT " + slice + ")";
            while (HistoryKeeper.active()) {
                int deleted = db.withQuiet(c -> {
                    try (PreparedStatement ps = c.prepareStatement(sql)) {
                        ps.setLong(1, cutoff);
                        return ps.executeUpdate();
                    }
                }, 0);
                total += deleted;
                if (deleted < slice) break;
                try { Thread.sleep(50); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return total;
                }
            }
        }
        if (total > 0) HistoryKeeper.LOGGER.info("[HistoryKeeper] purged {} record(s) older than {} day(s)", total, days);
        return total;
    }

    public void shutdown() { scheduler.shutdownNow(); }
}
