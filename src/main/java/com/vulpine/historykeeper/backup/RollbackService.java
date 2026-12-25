package com.vulpine.historykeeper.backup;

import com.vulpine.historykeeper.HistoryKeeper;
import com.vulpine.historykeeper.db.Database;
import com.vulpine.historykeeper.db.LogWriter;
import com.vulpine.historykeeper.log.BlockChanges;
import com.vulpine.historykeeper.log.CompletableRunner;
import com.vulpine.historykeeper.util.BlockUtil;
import com.vulpine.historykeeper.util.NbtUtil;
import com.vulpine.historykeeper.util.Ticker;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

import java.nio.ByteBuffer;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Rollback of logged block changes in an area and time window, and restore of chunk snapshots.
 * All of them work out the final block for each position first, save what is there now so that
 * /hk undo can put it back, and only then touch the world, in slices of one per tick.
 */
public final class RollbackService {
    /** Hard ceiling on one rollback, so a huge query can never exhaust the heap. */
    public static final int MAX_CHANGES = 200_000;
    /** Blocks handled per tick, so a large rollback never freezes the server. */
    private static final int BLOCKS_PER_TICK = 2_000;

    /** Tell clients, but not neighbours or observers, and drop nothing. */
    private static final int QUIET = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;

    /** Set while blocks are being put back, so that this is not logged as somebody's doing. */
    private static boolean applying;
    public static boolean applying() { return applying; }
    /** The server stopped, perhaps halfway. */
    public static void reset() { busy = false; }
    /** One at a time: two over the same blocks would each save the other's half-finished work as undo data. */
    private static boolean busy;

    /** One position and the block it should get. */
    record Target(BlockPos pos, BlockState state, CompoundTag tile) { }

    // ---------- planning an area rollback ----------

    /** A logged change, oldest first. */
    public record Change(long id, int x, int y, int z, String actor, boolean player, String old, byte[] nbt) { }

    /** What one position goes back to, and the rows that covers. */
    public static final class Revert {
        final Change first;
        final List<Long> ids = new ArrayList<>();
        Revert(Change first) { this.first = first; }
        public String old() { return first.old; }
        public List<Long> ids() { return ids; }
    }

    public static final class Plan {
        public final Map<BlockPos, Revert> reverts = new LinkedHashMap<>();
        /** Positions left alone because another player changed them after the actor did. */
        public int kept;
    }

    /**
     * Each position goes back to what it was before the first change in the window. With an actor,
     * only that player's changes count, and a position another player has changed since is left
     * alone, so undoing a griefer does not undo the repairs.
     *
     * @param changes oldest first
     */
    public static Plan plan(List<Change> changes, String actor) {
        Plan plan = new Plan();
        Set<BlockPos> overwritten = new HashSet<>();
        for (Change ch : changes) {
            BlockPos pos = new BlockPos(ch.x, ch.y, ch.z);
            boolean theirs = actor == null || actor.equalsIgnoreCase(ch.actor);
            Revert r = plan.reverts.get(pos);
            if (theirs) {
                if (r == null) plan.reverts.put(pos, r = new Revert(ch));
                overwritten.remove(pos);
                r.ids.add(ch.id);
            } else if (r != null) {
                if (ch.player) {
                    plan.reverts.remove(pos);
                    overwritten.add(pos);
                } else {
                    r.ids.add(ch.id); // fire, fluids and mobs after the actor's change go with it
                }
            }
        }
        plan.kept = overwritten.size();
        return plan;
    }

    /**
     * Rolls back logged block changes in a square around a position, at any height.
     *
     * @param seconds only changes newer than this are reverted
     * @param actor   optional player name filter (null = everyone)
     */
    public static void rollbackArea(ServerLevel level, BlockPos center, int radius, long seconds,
                                    String actor, String operator, Consumer<String> feedback) {
        Database db = HistoryKeeper.db();
        if (db == null) { feedback.accept("Database is not available."); return; }
        long cutoff = System.currentTimeMillis() - seconds * 1000L;
        String params = "x=" + center.getX() + " z=" + center.getZ() + " radius=" + radius + " seconds=" + seconds
                + (actor == null ? "" : " actor=" + actor);
        new AreaRollback(level, center, radius, cutoff, actor, new Undo(operator, "area", params), feedback).start();
    }

    /**
     * Fire and lava do not wait for the lookup: what they do between it and the moment the blocks go
     * back is only in the log afterwards. So once done this looks for changes that came in late, and
     * handles those positions again until there are none.
     */
    private static final class AreaRollback {
        private static final int MAX_PASSES = 6;
        final ServerLevel level;
        final BlockPos center;
        final int radius;
        final long cutoff;
        final String actor, dim;
        final Undo undo;
        final Consumer<String> feedback;
        /** Every change found so far, oldest first. */
        final List<Change> changes = new ArrayList<>();
        final Set<Long> handled = new HashSet<>();
        final Set<Long> seen = new HashSet<>();
        int pass = 0, changed = 0;
        String note = "";

        AreaRollback(ServerLevel level, BlockPos center, int radius, long cutoff, String actor, Undo undo, Consumer<String> feedback) {
            this.level = level; this.center = center; this.radius = radius; this.cutoff = cutoff;
            this.actor = actor; this.undo = undo; this.feedback = feedback;
            this.dim = BlockUtil.dimKey(level);
        }

        void start() { CompletableRunner.run(this::pass); }

        /** Not on the server thread. */
        private void pass() {
            List<Target> targets;
            try {
                targets = find();
            } catch (SQLException | RuntimeException e) {
                HistoryKeeper.LOGGER.error("[HistoryKeeper] rollback lookup failed", e);
                if (pass == 0) feedback.accept("Lookup failed; see the server log.");
                else HistoryKeeper.onServerThread(this::finish);
                return;
            }
            if (targets == null) return; // too many
            if (targets.isEmpty()) {
                if (pass == 0) feedback.accept("Nothing to roll back." + note);
                else HistoryKeeper.onServerThread(this::finish);
                return;
            }
            HistoryKeeper.onServerThread(() -> {
                if (pass == 0 && !begin(feedback)) return;
                pass++;
                apply(level, targets, undo, feedback, n -> {
                    changed += n;
                    if (pass < MAX_PASSES) start();
                    else finish();
                });
            });
        }

        private void finish() {
            busy = false;
            feedback.accept("Rolled back " + changed + " block(s)." + note);
        }

        /** The positions that new changes touched, or null when there are too many. */
        private List<Target> find() throws SQLException {
            // the last second or so may still be queued
            LogWriter writer = HistoryKeeper.writer();
            if (writer != null) writer.awaitWritten(5_000);
            List<Change> found = query();
            if (found.size() > MAX_CHANGES && pass == 0) {
                feedback.accept("Too many changes match (" + MAX_CHANGES + "+). Narrow the radius or time window.");
                return null;
            }
            for (Change c : found) if (seen.add(c.id)) changes.add(c);
            Plan plan = plan(changes, actor);
            note = plan.kept == 0 ? "" : " Left " + plan.kept + " block(s) alone that another player has changed since.";

            List<Target> targets = new ArrayList<>();
            int unknown = 0;
            for (Map.Entry<BlockPos, Revert> e : plan.reverts.entrySet()) {
                List<Long> fresh = new ArrayList<>();
                for (Long id : e.getValue().ids) if (handled.add(id)) fresh.add(id);
                Change first = e.getValue().first;
                BlockState state = first.old == null ? Blocks.AIR.defaultBlockState() : BlockUtil.deserialize(level, first.old);
                if (state == null) { unknown++; continue; }
                if (fresh.isEmpty()) continue;
                targets.add(new Target(e.getKey(), state, NbtUtil.fromBytes(first.nbt)));
                undo.ids.addAll(fresh);
            }
            if (unknown > 0) note += " Skipped " + unknown + " block(s) whose mod is gone.";
            return targets;
        }

        private List<Change> query() throws SQLException {
            Database db = HistoryKeeper.db();
            if (db == null) throw new SQLException("database is closed");
            return db.with(c -> {
                List<Change> out = new ArrayList<>();
                // newest first, so that hitting the limit can be told apart from having it all
                String sql = "SELECT b.id,b.x,b.y,b.z,a.name,a.uuid,os.state,b.old_nbt FROM " + db.t("blocks") + " b" +
                        " JOIN " + db.t("actors") + " a ON a.id=b.actor_id" +
                        " LEFT JOIN " + db.t("states") + " os ON os.id=b.old_state_id" +
                        " WHERE b.dim_id=(SELECT id FROM " + db.t("dims") + " WHERE name=?)" +
                        " AND b.ts>=? AND b.rolled_back=0 AND b.x BETWEEN ? AND ? AND b.z BETWEEN ? AND ?" +
                        " ORDER BY b.ts DESC, b.id DESC LIMIT " + (MAX_CHANGES + 1);
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    ps.setFetchSize(1024);
                    ps.setString(1, dim);
                    ps.setLong(2, cutoff);
                    ps.setInt(3, center.getX() - radius); ps.setInt(4, center.getX() + radius);
                    ps.setInt(5, center.getZ() - radius); ps.setInt(6, center.getZ() + radius);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            out.add(new Change(rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getInt(4),
                                    rs.getString(5), rs.getString(6) != null, rs.getString(7), rs.getBytes(8)));
                        }
                    }
                }
                Collections.reverse(out);
                return out;
            });
        }
    }

    // ---------- applying ----------

    /** What gets saved to the rollbacks table before anything changes; it grows when an area rollback takes several passes. */
    private static final class Undo {
        final String operator, kind, params;
        /** Log rows this takes back. */
        final List<Long> ids = new ArrayList<>();
        final ListTag before = new ListTag();
        final Set<BlockPos> saved = new HashSet<>();
        long row = -1;
        Undo(String operator, String kind, String params) { this.operator = operator; this.kind = kind; this.params = params; }
    }

    private static boolean burnsOrFlows(BlockState s) { return s.getBlock() instanceof LiquidBlock || s.getBlock() instanceof BaseFireBlock; }

    /** Solid ground first, then what hangs on it from the bottom up, fluids and fire last. */
    private static int layer(BlockState s) {
        if (burnsOrFlows(s)) return 2;
        return s.isAir() || s.canOcclude() ? 0 : 1;
    }

    private static boolean begin(Consumer<String> feedback) {
        if (busy) { feedback.accept("Another rollback is still running. Try again in a moment."); return false; }
        busy = true;
        BlockChanges.forgetFlows();
        return true;
    }

    /**
     * Server thread, after {@link #begin}. done has to clear busy.
     *
     * @param undo null when this is itself an undo
     */
    private static void apply(ServerLevel level, List<Target> targets, Undo undo, Consumer<String> feedback,
                              Consumer<Integer> done) {
        targets.sort(Comparator.<Target>comparingInt(t -> layer(t.state)).thenComparingInt(t -> t.pos.getY()));
        if (targets.size() > BLOCKS_PER_TICK) feedback.accept("Working on " + targets.size() + " blocks...");

        Runnable write = () -> writeAll(level, targets, done);
        if (undo == null) { write.run(); return; }

        slices(level, targets, t -> {
            if (!undo.saved.add(t.pos)) return;
            CompoundTag u = new CompoundTag();
            u.putInt("x", t.pos.getX()); u.putInt("y", t.pos.getY()); u.putInt("z", t.pos.getZ());
            u.put("s", NbtUtils.writeBlockState(level.getBlockState(t.pos)));
            CompoundTag tile = blockEntityTag(level, t.pos);
            if (tile != null) u.put("be", tile);
            undo.before.add(u);
        }, () -> {
            CompoundTag root = new CompoundTag();
            root.putString("Dim", BlockUtil.dimKey(level));
            root.put("Blocks", undo.before);
            ByteBuffer ids = ByteBuffer.allocate(undo.ids.size() * 8);
            for (long id : undo.ids) ids.putLong(id);
            root.putByteArray("Rows", ids.array());
            CompletableRunner.run(() -> {
                Database db = HistoryKeeper.db();
                boolean saved = db != null && db.withQuiet(c -> {
                    if (undo.row < 0) {
                        try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + db.t("rollbacks") +
                                " (ts,operator,kind,params,affected,undo_data) VALUES (?,?,?,?,?,?)", Statement.RETURN_GENERATED_KEYS)) {
                            ps.setLong(1, System.currentTimeMillis());
                            ps.setString(2, undo.operator);
                            ps.setString(3, undo.kind);
                            ps.setString(4, undo.params);
                            ps.setInt(5, undo.saved.size());
                            ps.setBytes(6, NbtUtil.toBytes(root));
                            ps.executeUpdate();
                            try (ResultSet key = ps.getGeneratedKeys()) {
                                if (key.next()) undo.row = key.getLong(1);
                            }
                        }
                    } else {
                        try (PreparedStatement ps = c.prepareStatement("UPDATE " + db.t("rollbacks") +
                                " SET affected=?, undo_data=? WHERE id=?")) {
                            ps.setInt(1, undo.saved.size());
                            ps.setBytes(2, NbtUtil.toBytes(root));
                            ps.setLong(3, undo.row);
                            ps.executeUpdate();
                        }
                    }
                    return true;
                }, false);
                if (saved) markRolledBack(db, undo.ids, true);
                HistoryKeeper.onServerThread(() -> {
                    if (saved) { write.run(); return; }
                    busy = false;
                    feedback.accept("Could not save undo data, so nothing was changed; see the server log.");
                });
            });
        });
    }

    private static void writeAll(ServerLevel level, List<Target> targets, Consumer<Integer> done) {
        int[] changed = {0};
        // Put out fires and drain fluids first, or they eat what is being restored next to them.
        slices(level, targets, t -> {
            if (burnsOrFlows(level.getBlockState(t.pos)) && !burnsOrFlows(t.state)) {
                level.setBlock(t.pos, Blocks.AIR.defaultBlockState(), QUIET);
                if (t.state.isAir()) changed[0]++;
            }
        }, () -> slices(level, targets, t -> {
            if (put(level, t)) changed[0]++;
        // Torches, doors and the like can pop off before their support is back. Give them a second go.
        }, () -> slices(level, targets, t -> {
            if (level.getBlockState(t.pos).getBlock() != t.state.getBlock()) put(level, t);
        // Nothing told the neighbours so far. Now water settles, leftovers of removed lava dry up, fences connect.
        }, () -> slices(level, targets, t -> settle(level, t.pos), () -> {
            done.accept(changed[0]);
        }))));
    }

    private static void settle(ServerLevel level, BlockPos pos) {
        BlockState now = level.getBlockState(pos);
        level.updateNeighborsAt(pos, now.getBlock());
        now.updateNeighbourShapes(level, pos, Block.UPDATE_CLIENTS);
    }

    /** What /hk undo puts back; machines and chests included. */
    private static CompoundTag blockEntityTag(ServerLevel level, BlockPos pos) {
        BlockEntity be = level.getBlockEntity(pos);
        try {
            return be == null ? null : be.saveWithoutMetadata(level.registryAccess());
        } catch (RuntimeException e) {
            HistoryKeeper.swallow("saving the block at " + pos, e);
            return null;
        }
    }

    /** @return true when this changed something. */
    private static boolean put(ServerLevel level, Target t) {
        try {
            BlockState now = level.getBlockState(t.pos);
            if (now == t.state && t.tile == null) return false;
            if (now != t.state) level.setBlock(t.pos, t.state, QUIET);
            BlockEntity be = t.tile == null ? null : level.getBlockEntity(t.pos);
            if (be != null) {
                CompoundTag tag = t.tile.copy();
                tag.putInt("x", t.pos.getX()); tag.putInt("y", t.pos.getY()); tag.putInt("z", t.pos.getZ());
                be.loadWithComponents(tag, level.registryAccess());
                be.setChanged();
                level.sendBlockUpdated(t.pos, t.state, t.state, Block.UPDATE_ALL);
            }
            return true;
        } catch (RuntimeException e) {
            HistoryKeeper.LOGGER.error("[HistoryKeeper] failed restoring {}", t.pos, e);
            return false;
        }
    }

    /** Runs work over all targets, BLOCKS_PER_TICK per tick, without drops and without logging, then the next step. */
    private static void slices(ServerLevel level, List<Target> targets, Consumer<Target> work, Runnable then) {
        slice(level, targets, 0, work, then);
    }

    private static void slice(ServerLevel level, List<Target> targets, int from, Consumer<Target> work, Runnable then) {
        int end = Math.min(targets.size(), from + BLOCKS_PER_TICK);
        applying = true;
        level.restoringBlockSnapshots = true; // NeoForge drops no items while this is set
        try {
            for (Target t : targets.subList(from, end)) work.accept(t);
        } catch (RuntimeException e) {
            busy = false;
            HistoryKeeper.LOGGER.error("[HistoryKeeper] rollback stopped half way; /hk undo puts back what it changed", e);
            return;
        } finally {
            applying = false;
            level.restoringBlockSnapshots = false;
        }
        if (end < targets.size()) Ticker.next(() -> slice(level, targets, end, work, then));
        else then.run();
    }

    // ---------- chunk snapshots ----------

    /** Restores stored snapshots of a square of chunks. backup 1 = most recent. Server thread. */
    public static void restoreChunks(ServerLevel level, int cx, int cz, int radius, int backup,
                                     String operator, Consumer<String> feedback) {
        Database db = HistoryKeeper.db();
        if (db == null) { feedback.accept("Database is not available."); return; }
        String dim = BlockUtil.dimKey(level);
        CompletableRunner.run(() -> {
            Map<ChunkPos, CompoundTag> found = new LinkedHashMap<>();
            for (int x = cx - radius; x <= cx + radius; x++) {
                for (int z = cz - radius; z <= cz + radius; z++) {
                    int chunkX = x, chunkZ = z;
                    CompoundTag tag = NbtUtil.fromBytes(db.withQuiet(c -> {
                        try (PreparedStatement ps = c.prepareStatement("SELECT data FROM " + db.t("chunk_backups") +
                                " WHERE dimension=? AND chunk_x=? AND chunk_z=? ORDER BY ts DESC LIMIT 1 OFFSET ?")) {
                            ps.setString(1, dim); ps.setInt(2, chunkX); ps.setInt(3, chunkZ);
                            ps.setInt(4, Math.max(0, backup - 1));
                            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getBytes(1) : null; }
                        }
                    }, null));
                    if (tag != null) found.put(new ChunkPos(x, z), tag);
                }
            }
            int side = 2 * radius + 1;
            if (found.isEmpty()) { feedback.accept("No backup #" + backup + " for " + (radius == 0 ? "this chunk." : "these chunks.")); return; }
            String params = "chunk=" + cx + "," + cz + " radius=" + radius + " backup=" + backup;
            String note = " in " + found.size() + " of " + side * side + " chunk(s).";
            List<Target> targets = new ArrayList<>();
            HistoryKeeper.onServerThread(() -> compare(level, new ArrayDeque<>(found.entrySet()), targets, feedback, () -> {
                if (!begin(feedback)) return;
                apply(level, targets, new Undo(operator, "chunk", params), feedback, n -> {
                    busy = false;
                    feedback.accept("Restored " + n + " block(s)" + note);
                });
            }));
        });
    }

    /** One chunk per tick: collects the blocks that differ from the snapshot, and all that hold data. */
    private static void compare(ServerLevel level, Deque<Map.Entry<ChunkPos, CompoundTag>> chunks, List<Target> out,
                                Consumer<String> feedback, Runnable then) {
        Map.Entry<ChunkPos, CompoundTag> e = chunks.poll();
        if (e == null) { then.run(); return; }
        CompoundTag tag = e.getValue();
        int baseX = e.getKey().getMinBlockX(), baseZ = e.getKey().getMinBlockZ();
        ListTag paletteTag = tag.getList("Palette", 10);
        BlockState[] palette = new BlockState[paletteTag.size()];
        for (int i = 0; i < palette.length; i++) palette[i] = readState(level, paletteTag.getCompound(i));
        Map<BlockPos, CompoundTag> tiles = new HashMap<>();
        ListTag tileTags = tag.getList("BlockEntities", 10);
        for (int i = 0; i < tileTags.size(); i++) {
            CompoundTag t = tileTags.getCompound(i);
            tiles.put(new BlockPos(baseX + t.getInt("x"), t.getInt("y"), baseZ + t.getInt("z")), t.getCompound("be"));
        }
        int[] data = tag.getIntArray("Data");
        for (int i = 0; i < data.length; i++) {
            BlockState state = data[i] >= 0 && data[i] < palette.length ? palette[data[i]] : null;
            if (state == null) continue; // from a mod that is gone
            BlockPos pos = new BlockPos(baseX + i % 16, tag.getInt("MinY") + i / 256, baseZ + i % 256 / 16);
            CompoundTag tile = tiles.get(pos);
            if (tile != null || level.getBlockState(pos) != state) out.add(new Target(pos, state, tile));
        }
        if (out.size() > MAX_CHANGES) {
            feedback.accept("Too many blocks differ (" + MAX_CHANGES + "+). Use a smaller radius.");
            return;
        }
        Ticker.next(() -> compare(level, chunks, out, feedback, then));
    }

    // ---------- undo ----------

    /** Reverts the most recent rollback that was not undone yet, in whichever dimension it was. */
    public static void undo(ServerLevel here, Consumer<String> feedback) {
        Database db = HistoryKeeper.db();
        if (db == null) { feedback.accept("Database is not available."); return; }
        CompletableRunner.run(() -> {
            long[] id = {0};
            CompoundTag tag = NbtUtil.fromBytes(db.withQuiet(c -> {
                try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT id,undo_data FROM " +
                        db.t("rollbacks") + " WHERE undone=0 AND undo_data IS NOT NULL ORDER BY ts DESC, id DESC LIMIT 1")) {
                    if (!rs.next()) return null;
                    id[0] = rs.getLong(1);
                    return rs.getBytes(2);
                }
            }, null));
            if (tag == null) { feedback.accept("Nothing to undo."); return; }
            HistoryKeeper.onServerThread(() -> {
                // undo data written before 1.4.0 does not say which dimension it is for
                ServerLevel level = tag.contains("Dim") ? here.getServer().getLevel(ResourceKey.create(Registries.DIMENSION,
                        ResourceLocation.parse(tag.getString("Dim")))) : here;
                if (level == null) { feedback.accept("Dimension " + tag.getString("Dim") + " is not available."); return; }
                List<Target> targets = new ArrayList<>();
                ListTag blocks = tag.getList("Blocks", 10);
                for (int i = 0; i < blocks.size(); i++) {
                    CompoundTag b = blocks.getCompound(i);
                    BlockState state = readState(level, b.getCompound("s"));
                    targets.add(new Target(new BlockPos(b.getInt("x"), b.getInt("y"), b.getInt("z")), state,
                            b.contains("be") ? b.getCompound("be") : null));
                }
                if (!begin(feedback)) return;
                apply(level, targets, null, feedback, n -> {
                    busy = false;
                    CompletableRunner.run(() -> {
                        List<Long> ids = new ArrayList<>();
                        ByteBuffer rows = ByteBuffer.wrap(tag.getByteArray("Rows"));
                        while (rows.remaining() >= 8) ids.add(rows.getLong());
                        markRolledBack(db, ids, false); // so that the same rollback can be run again
                        db.withQuiet(c -> {
                            try (PreparedStatement ps = c.prepareStatement("UPDATE " + db.t("rollbacks") + " SET undone=1 WHERE id=?")) {
                                ps.setLong(1, id[0]);
                                ps.executeUpdate();
                            }
                            return null;
                        }, null);
                        feedback.accept("Undid the last rollback (" + n + " block(s)).");
                    });
                });
            });
        });
    }

    private static BlockState readState(ServerLevel level, CompoundTag tag) {
        return NbtUtils.readBlockState(level.holderLookup(Registries.BLOCK), tag);
    }

    private static void markRolledBack(Database db, List<Long> ids, boolean value) {
        if (ids.isEmpty()) return;
        db.withQuiet(c -> {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement("UPDATE " + db.t("blocks") + " SET rolled_back=? WHERE id=?")) {
                for (int i = 0; i < ids.size(); i++) {
                    ps.setInt(1, value ? 1 : 0);
                    ps.setLong(2, ids.get(i));
                    ps.addBatch();
                    if (i % 5_000 == 4_999) ps.executeBatch();
                }
                ps.executeBatch();
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
            return null;
        }, null);
    }

    private RollbackService() { }
}
