package com.vulpine.historykeeper.log;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import com.vulpine.historykeeper.util.BlockUtil;

/**
 * A block that changes others by itself: a drill, a dispenser, a TNT block. Whoever placed it is
 * looked up when the change is written, see {@link com.vulpine.historykeeper.db.Placers}.
 */
public record Machine(String dim, int x, int y, int z, String block) {

    static Machine at(Level level, BlockPos pos, BlockState state) {
        return new Machine(BlockUtil.dimKey(level), pos.getX(), pos.getY(), pos.getZ(),
                state.isAir() ? "" : BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString());
    }

    /** What it is called while nobody is known to have placed it. */
    String label() { return block.isEmpty() ? "#machine" : "#" + block.substring(block.indexOf(':') + 1); }

    CompoundTag save() {
        CompoundTag t = new CompoundTag();
        t.putString("dim", dim);
        t.putInt("x", x); t.putInt("y", y); t.putInt("z", z);
        t.putString("block", block);
        return t;
    }

    static Machine load(CompoundTag t) {
        return new Machine(t.getString("dim"), t.getInt("x"), t.getInt("y"), t.getInt("z"), t.getString("block"));
    }
}
