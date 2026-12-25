package com.vulpine.historykeeper.util;

import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.JsonToNBT;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTUtil;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.DimensionType;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.DimensionManager;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Serialize / restore block states as strings so rows stay human readable. */
public final class BlockUtil {
    /** Block states are singletons, so this is bounded by the registry. */
    private static final Map<IBlockState, String> SERIALIZED = new ConcurrentHashMap<>();
    private static final Map<Integer, String> DIM_KEYS = new ConcurrentHashMap<>();

    public static String dimKey(World world) { return dimKey(world.provider.getDimension()); }

    /**
     * 1.12.2 only has numeric dimension ids. The vanilla ones get the names newer versions use;
     * modded ones are "name:id", because several dimensions can share one type name.
     */
    public static String dimKey(int id) {
        switch (id) {
            case 0: return "minecraft:overworld";
            case -1: return "minecraft:the_nether";
            case 1: return "minecraft:the_end";
            default:
                String known = DIM_KEYS.get(id);
                if (known != null) return known;
                if (!DimensionManager.isDimensionRegistered(id)) return "dim:" + id;
                DimensionType type = DimensionManager.getProviderType(id);
                String key = type.getName() + ":" + id;
                DIM_KEYS.put(id, key);
                return key;
        }
    }

    /** Accepts a key from {@link #dimKey}, a short vanilla name or a bare id. Loads the dimension if needed. */
    public static WorldServer world(String dim) {
        Integer id = null;
        for (Integer known : DimensionManager.getStaticDimensionIDs()) {
            String key = dimKey(known);
            if (key.equalsIgnoreCase(dim) || key.equalsIgnoreCase("minecraft:" + dim) || known.toString().equals(dim)) id = known;
        }
        if (id == null) return null;
        WorldServer world = DimensionManager.getWorld(id);
        if (world == null) {
            DimensionManager.initDimension(id);
            world = DimensionManager.getWorld(id);
        }
        return world;
    }

    public static String blockKey(Block block) { return String.valueOf(Block.REGISTRY.getNameForObject(block)); }

    /** Registry name, plus ":meta" where the damage value picks a different item (wool colours, planks). */
    public static String itemKey(ItemStack st) {
        ResourceLocation id = st.getItem().getRegistryName();
        return st.getHasSubtypes() && st.getMetadata() != 0 ? id + ":" + st.getMetadata() : String.valueOf(id);
    }

    /** Vanilla NBT block state form, e.g. {Name:"minecraft:chest",Properties:{facing:"north"}} */
    public static String serialize(IBlockState state) {
        if (state == null) return null;
        String s = SERIALIZED.get(state);
        if (s == null) {
            s = NBTUtil.writeBlockState(new NBTTagCompound(), state).toString();
            SERIALIZED.put(state, s);
        }
        return s;
    }

    /** Null when unreadable or when the block no longer exists, so a removed mod never turns into air. */
    public static IBlockState deserialize(String s) {
        if (s == null || s.isEmpty()) return null;
        try {
            return readState(JsonToNBT.getTagFromJson(s));
        } catch (Exception e) {
            return null;
        }
    }

    public static IBlockState readState(NBTTagCompound tag) {
        if (!Block.REGISTRY.containsKey(new ResourceLocation(tag.getString("Name")))) return null;
        return NBTUtil.readBlockState(tag);
    }

    /** Short display form, e.g. minecraft:chest. */
    public static String displayName(String serialized) {
        if (serialized == null) return "air";
        int i = serialized.indexOf("Name:\"");
        if (i < 0) return serialized;
        int j = serialized.indexOf('"', i + 6);
        return j < 0 ? serialized : serialized.substring(i + 6, j);
    }

    public static NBTTagCompound tileTag(World world, BlockPos pos) {
        TileEntity te = world.getTileEntity(pos);
        if (te == null) return null;
        try {
            return te.writeToNBT(new NBTTagCompound());
        } catch (Exception e) {
            return null;
        }
    }

    public static byte[] tileNbt(World world, BlockPos pos) { return NbtUtil.toBytes(tileTag(world, pos)); }

    public static boolean isAir(IBlockState state) { return state.getBlock() == Blocks.AIR; }

    private BlockUtil() { }
}
