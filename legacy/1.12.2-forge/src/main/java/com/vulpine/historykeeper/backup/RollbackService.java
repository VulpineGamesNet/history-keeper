package com.vulpine.historykeeper.backup;

import com.vulpine.historykeeper.HistoryKeeper;
import com.vulpine.historykeeper.db.Database;
import com.vulpine.historykeeper.db.LogWriter;
import com.vulpine.historykeeper.log.CompletableRunner;
import com.vulpine.historykeeper.util.BlockUtil;
import com.vulpine.historykeeper.util.NbtUtil;
import com.vulpine.historykeeper.util.Ticker;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;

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

    /** Set while blocks are being put back, so that this is not logged as somebody's doing. */
    private static boolean applying;
    public static boolean applying() { return applying; }
    /** One at a time: two over the same blocks would each save the other's half-finished work as undo data. */
    private static boolean busy;

    /** One position and the block it should get. */
    static final class Target {
        final BlockPos pos;
        final IBlockState state;
        final NBTTagCompound tile;
        Target(BlockPos pos, IBlockState state, NBTTagCompound tile) { this.pos = pos; this.state = state; this.tile = tile; }
    }

    // ---------- planning an area rollback ----------

    /** A logged change, oldest first. */
    public static final class Change {
        final long id; final int x, y, z; final String actor; final boolean player; final String old; final byte[] nbt;
        public Change(long id, int x, int y, int z, String actor, boolean player, String old, byte[] nbt) {
            this.id = id; this.x = x; this.y = y; this.z = z;
            this.actor = actor; this.player = player; this.old = old; this.nbt = nbt;
        }
    }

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
    public static void rollbackArea(WorldServer world, BlockPos center, int radius, long seconds,
                                    String actor, String operator, Consumer<String> feedback) {
        Database db = HistoryKeeper.db();
        if (db == null) { feedback.accept("Database is not available."); return; }
        long cutoff = System.currentTimeMillis() - seconds * 1000L;
        String params = "x=" + center.getX() + " z=" + center.getZ() + " radius=" + radius + " seconds=" + seconds
                + (actor == null ? "" : " actor=" + actor);
        new AreaRollback(world, center, radius, cutoff, actor, new Undo(operator, "area", params), feedback).start();
    }

    /**
     * Fire and lava do not wait for the lookup: what they do between it and the moment the blocks go
     * back is only in the log afterwards. So once done this looks for changes that came in late, and
     * handles those positions again until there are none.
     */
    private static final class AreaRollback {
        private static final int MAX_PASSES = 6;
        final WorldServer world;
        final BlockPos center;
        final int radius;
        final long cutoff;
        final String actor, dim;
        final Undo undo;
        final Consumer<String> feedback;
        /** Every change found so far, oldest first. */
        final List<Change> changes = new ArrayList<>();
        final Set<Long> handled = new HashSet<>();
        /** By id and not "newer than the last one": with several writer threads ids can show up out of order. */
        final Set<Long> seen = new HashSet<>();
        int pass = 0, changed = 0;
        String note = "";

        AreaRollback(WorldServer world, BlockPos center, int radius, long cutoff, String actor, Undo undo, Consumer<String> feedback) {
            this.world = world; this.center = center; this.radius = radius; this.cutoff = cutoff;
            this.actor = actor; this.undo = undo; this.feedback = feedback;
            this.dim = BlockUtil.dimKey(world);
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
                apply(world, targets, undo, feedback, n -> {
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
                IBlockState state = first.old == null ? Blocks.AIR.getDefaultState() : BlockUtil.deserialize(first.old);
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
        final NBTTagList before = new NBTTagList();
        final Set<BlockPos> saved = new HashSet<>();
        long row = -1;
        Undo(String operator, String kind, String params) { this.operator = operator; this.kind = kind; this.params = params; }
    }

    private static boolean burnsOrFlows(IBlockState s) { return s.getMaterial().isLiquid() || s.getMaterial() == Material.FIRE; }

    /** Solid ground first, then what hangs on it from the bottom up, fluids and fire last. */
    private static int layer(IBlockState s) {
        if (burnsOrFlows(s)) return 2;
        return s.getMaterial() == Material.AIR || s.isFullCube() ? 0 : 1;
    }

    private static boolean begin(Consumer<String> feedback) {
        if (busy) { feedback.accept("Another rollback is still running. Try again in a moment."); return false; }
        busy = true;
        return true;
    }

    /**
     * Server thread, after {@link #begin}. done has to clear busy.
     *
     * @param undo null when this is itself an undo
     */
    private static void apply(WorldServer world, List<Target> targets, Undo undo, Consumer<String> feedback,
                              Consumer<Integer> done) {
        targets.sort(Comparator.<Target>comparingInt(t -> layer(t.state)).thenComparingInt(t -> t.pos.getY()));
        if (targets.size() > BLOCKS_PER_TICK) feedback.accept("Working on " + targets.size() + " blocks...");

        Runnable write = () -> writeAll(world, targets, done);
        if (undo == null) { write.run(); return; }

        slices(world, targets, t -> {
            if (!undo.saved.add(t.pos)) return;
            NBTTagCompound u = new NBTTagCompound();
            u.setInteger("x", t.pos.getX()); u.setInteger("y", t.pos.getY()); u.setInteger("z", t.pos.getZ());
            u.setString("s", BlockUtil.serialize(world.getBlockState(t.pos)));
            NBTTagCompound tile = BlockUtil.tileTag(world, t.pos);
            if (tile != null) u.setTag("be", tile);
            undo.before.appendTag(u);
        }, () -> {
            NBTTagCompound root = new NBTTagCompound();
            root.setString("Dim", BlockUtil.dimKey(world));
            root.setTag("Blocks", undo.before);
            ByteBuffer ids = ByteBuffer.allocate(undo.ids.size() * 8);
            for (long id : undo.ids) ids.putLong(id);
            root.setByteArray("Rows", ids.array());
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

    private static void writeAll(WorldServer world, List<Target> targets, Consumer<Integer> done) {
        int[] changed = {0};
        // Put out fires and drain fluids first, or they eat what is being restored next to them.
        slices(world, targets, t -> {
            if (burnsOrFlows(world.getBlockState(t.pos)) && !burnsOrFlows(t.state)) {
                world.setBlockState(t.pos, Blocks.AIR.getDefaultState(), 2);
                if (t.state.getMaterial() == Material.AIR) changed[0]++;
            }
        }, () -> slices(world, targets, t -> {
            if (put(world, t)) changed[0]++;
        // Torches, doors and the like can pop off before their support is back. Give them a second go.
        }, () -> slices(world, targets, t -> {
            if (world.getBlockState(t.pos).getBlock() != t.state.getBlock()) put(world, t);
        // Nothing told the neighbours so far. Now water settles, leftovers of removed lava dry up, fences connect.
        }, () -> slices(world, targets, t -> world.notifyNeighborsRespectDebug(t.pos, t.state.getBlock(), false), () -> {
            done.accept(changed[0]);
        }))));
    }

    /** @return true when this changed something. */
    private static boolean put(WorldServer world, Target t) {
        try {
            IBlockState now = world.getBlockState(t.pos);
            if (now == t.state && t.tile == null) return false;
            // 2 = tell clients but not neighbours, 16 = no observers
            if (now != t.state) world.setBlockState(t.pos, t.state, 2 | 16);
            if (t.tile != null && t.state.getBlock().hasTileEntity(t.state)) {
                NBTTagCompound tag = t.tile.copy();
                tag.setInteger("x", t.pos.getX()); tag.setInteger("y", t.pos.getY()); tag.setInteger("z", t.pos.getZ());
                TileEntity te = world.getTileEntity(t.pos);
                if (te == null) {
                    te = TileEntity.create(world, tag);
                    if (te != null) world.setTileEntity(t.pos, te);
                } else {
                    te.readFromNBT(tag);
                }
                if (te != null) te.markDirty();
                world.notifyBlockUpdate(t.pos, t.state, t.state, 3);
            }
            return true;
        } catch (RuntimeException e) {
            HistoryKeeper.LOGGER.error("[HistoryKeeper] failed restoring {}", t.pos, e);
            return false;
        }
    }

    /** Runs work over all targets, BLOCKS_PER_TICK per tick, without drops and without logging, then the next step. */
    private static void slices(WorldServer world, List<Target> targets, Consumer<Target> work, Runnable then) {
        slice(world, targets, 0, work, then);
    }

    private static void slice(WorldServer world, List<Target> targets, int from, Consumer<Target> work, Runnable then) {
        int end = Math.min(targets.size(), from + BLOCKS_PER_TICK);
        applying = true;
        world.restoringBlockSnapshots = true; // Forge drops no items while this is set
        try {
            for (Target t : targets.subList(from, end)) work.accept(t);
        } catch (RuntimeException e) {
            busy = false;
            HistoryKeeper.LOGGER.error("[HistoryKeeper] rollback stopped half way; /hk undo puts back what it changed", e);
            return;
        } finally {
            applying = false;
            world.restoringBlockSnapshots = false;
        }
        if (end < targets.size()) Ticker.next(() -> slice(world, targets, end, work, then));
        else then.run();
    }

    // ---------- chunk snapshots ----------

    /** Restores stored snapshots of a square of chunks. backup 1 = most recent. Server thread. */
    public static void restoreChunks(WorldServer world, int cx, int cz, int radius, int backup,
                                     String operator, Consumer<String> feedback) {
        Database db = HistoryKeeper.db();
        if (db == null) { feedback.accept("Database is not available."); return; }
        String dim = BlockUtil.dimKey(world);
        CompletableRunner.run(() -> {
            Map<ChunkPos, NBTTagCompound> found = new LinkedHashMap<>();
            for (int x = cx - radius; x <= cx + radius; x++) {
                for (int z = cz - radius; z <= cz + radius; z++) {
                    int chunkX = x, chunkZ = z;
                    NBTTagCompound tag = NbtUtil.fromBytes(db.withQuiet(c -> {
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
            HistoryKeeper.onServerThread(() -> compare(world, new ArrayDeque<>(found.entrySet()), targets, feedback, () -> {
                if (!begin(feedback)) return;
                apply(world, targets, new Undo(operator, "chunk", params), feedback, n -> {
                    busy = false;
                    feedback.accept("Restored " + n + " block(s)" + note);
                });
            }));
        });
    }

    /** One chunk per tick: collects the blocks that differ from the snapshot, and all that hold data. */
    private static void compare(WorldServer world, Deque<Map.Entry<ChunkPos, NBTTagCompound>> chunks, List<Target> out,
                                Consumer<String> feedback, Runnable then) {
        Map.Entry<ChunkPos, NBTTagCompound> e = chunks.poll();
        if (e == null) { then.run(); return; }
        NBTTagCompound tag = e.getValue();
        int baseX = e.getKey().getXStart(), baseZ = e.getKey().getZStart();
        NBTTagList paletteTag = tag.getTagList("Palette", 10);
        IBlockState[] palette = new IBlockState[paletteTag.tagCount()];
        for (int i = 0; i < palette.length; i++) palette[i] = BlockUtil.readState(paletteTag.getCompoundTagAt(i));
        Map<BlockPos, NBTTagCompound> tiles = new HashMap<>();
        NBTTagList tileTags = tag.getTagList("BlockEntities", 10);
        for (int i = 0; i < tileTags.tagCount(); i++) {
            NBTTagCompound t = tileTags.getCompoundTagAt(i);
            tiles.put(new BlockPos(baseX + t.getInteger("x"), t.getInteger("y"), baseZ + t.getInteger("z")), t.getCompoundTag("be"));
        }
        int[] data = tag.getIntArray("Data");
        for (int i = 0; i < data.length; i++) {
            IBlockState state = data[i] >= 0 && data[i] < palette.length ? palette[data[i]] : null;
            if (state == null) continue; // from a mod that is gone
            BlockPos pos = new BlockPos(baseX + i % 16, tag.getInteger("MinY") + i / 256, baseZ + i % 256 / 16);
            NBTTagCompound tile = tiles.get(pos);
            if (tile != null || world.getBlockState(pos) != state) out.add(new Target(pos, state, tile));
        }
        if (out.size() > MAX_CHANGES) {
            feedback.accept("Too many blocks differ (" + MAX_CHANGES + "+). Use a smaller radius.");
            return;
        }
        Ticker.next(() -> compare(world, chunks, out, feedback, then));
    }

    // ---------- undo ----------

    /** Reverts the most recent rollback that was not undone yet, in whichever dimension it was. */
    public static void undo(Consumer<String> feedback) {
        Database db = HistoryKeeper.db();
        if (db == null) { feedback.accept("Database is not available."); return; }
        CompletableRunner.run(() -> {
            long[] id = {0};
            NBTTagCompound tag = NbtUtil.fromBytes(db.withQuiet(c -> {
                try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT id,undo_data FROM " +
                        db.t("rollbacks") + " WHERE undone=0 AND undo_data IS NOT NULL ORDER BY ts DESC, id DESC LIMIT 1")) {
                    if (!rs.next()) return null;
                    id[0] = rs.getLong(1);
                    return rs.getBytes(2);
                }
            }, null));
            if (tag == null) { feedback.accept("Nothing to undo."); return; }
            HistoryKeeper.onServerThread(() -> {
                WorldServer world = BlockUtil.world(tag.getString("Dim"));
                if (world == null) { feedback.accept("Dimension " + tag.getString("Dim") + " is not available."); return; }
                List<Target> targets = new ArrayList<>();
                NBTTagList blocks = tag.getTagList("Blocks", 10);
                for (int i = 0; i < blocks.tagCount(); i++) {
                    NBTTagCompound b = blocks.getCompoundTagAt(i);
                    IBlockState state = BlockUtil.deserialize(b.getString("s"));
                    if (state == null) continue;
                    targets.add(new Target(new BlockPos(b.getInteger("x"), b.getInteger("y"), b.getInteger("z")), state,
                            b.hasKey("be", 10) ? b.getCompoundTag("be") : null));
                }
                if (!begin(feedback)) return;
                apply(world, targets, null, feedback, n -> {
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
