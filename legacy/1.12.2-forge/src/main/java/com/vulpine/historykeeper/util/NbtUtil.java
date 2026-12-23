package com.vulpine.historykeeper.util;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

/** Helpers to move NBT in and out of BLOB columns. */
public final class NbtUtil {

    /** Gzipped. */
    public static byte[] toBytes(NBTTagCompound tag) {
        if (tag == null) return null;
        try (ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            CompressedStreamTools.writeCompressed(tag, bos);
            return bos.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    public static NBTTagCompound fromBytes(byte[] data) {
        if (data == null || data.length == 0) return null;
        try (ByteArrayInputStream bis = new ByteArrayInputStream(data)) {
            return CompressedStreamTools.readCompressed(bis);
        } catch (IOException e) {
            return null;
        }
    }

    public static NBTTagCompound saveStack(ItemStack stack) {
        return stack.isEmpty() ? new NBTTagCompound() : stack.writeToNBT(new NBTTagCompound());
    }

    /** Empty for an item whose mod is gone; callers that write back must keep the raw tag then. */
    public static ItemStack loadStack(NBTTagCompound tag) {
        return tag == null || tag.isEmpty() ? ItemStack.EMPTY : new ItemStack(tag);
    }

    private NbtUtil() { }
}
