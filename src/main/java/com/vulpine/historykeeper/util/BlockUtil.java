package com.vulpine.historykeeper.util;

import com.mojang.serialization.DataResult;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/** Serialize / restore block states as strings so rows stay human readable. */
public final class BlockUtil {

    public static String dimKey(Level level) {
        return level.dimension().location().toString();
    }

    public static String itemKey(net.minecraft.world.item.ItemStack st) {
        return net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(st.getItem()).toString();
    }

    /** Vanilla NBT block state form, e.g. {Name:"minecraft:chest",Properties:{facing:"north"}} */
    public static String serialize(BlockState state) {
        if (state == null) return null;
        return NbtUtils.writeBlockState(state).toString();
    }

    public static BlockState deserialize(ServerLevel level, String s) {
        if (s == null || s.isBlank()) return null;
        try {
            CompoundTag tag = net.minecraft.nbt.TagParser.parseTag(s);
            return NbtUtils.readBlockState(level.holderLookup(net.minecraft.core.registries.Registries.BLOCK), tag);
        } catch (Exception e) {
            return null;
        }
    }

    /** Short display form, e.g. minecraft:chest[facing=north] -> minecraft:chest */
    public static String displayName(String serialized) {
        if (serialized == null) return "air";
        int i = serialized.indexOf("Name:\"");
        if (i < 0) return serialized;
        int j = serialized.indexOf('"', i + 6);
        return j < 0 ? serialized : serialized.substring(i + 6, j);
    }

    public static byte[] blockEntityNbt(ServerLevel level, BlockPos pos) {
        BlockEntity be = level.getBlockEntity(pos);
        if (be == null) return null;
        try {
            return NbtUtil.toBytes(be.saveWithoutMetadata(level.registryAccess()));
        } catch (Exception e) {
            return null;
        }
    }

    private BlockUtil() { }
}
