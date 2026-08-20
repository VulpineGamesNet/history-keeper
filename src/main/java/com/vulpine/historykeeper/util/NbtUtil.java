package com.vulpine.historykeeper.util;

import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.item.ItemStack;

import java.io.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Helpers to move NBT in and out of BLOB columns. */
public final class NbtUtil {

    public static byte[] toBytes(CompoundTag tag) {
        if (tag == null) return null;
        try (ByteArrayOutputStream bos = new ByteArrayOutputStream();
             GZIPOutputStream gz = new GZIPOutputStream(bos)) {
            NbtIo.writeCompressed(tag, gz);
            gz.finish();
            return bos.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    public static CompoundTag fromBytes(byte[] data) {
        if (data == null || data.length == 0) return null;
        try (ByteArrayInputStream bis = new ByteArrayInputStream(data);
             GZIPInputStream gz = new GZIPInputStream(bis)) {
            return NbtIo.readCompressed(gz, NbtAccounter.unlimitedHeap());
        } catch (IOException e) {
            return null;
        }
    }

    public static CompoundTag saveStack(ItemStack stack, HolderLookup.Provider lookup) {
        if (stack.isEmpty()) return new CompoundTag();
        return (CompoundTag) stack.save(lookup, new CompoundTag());
    }

    public static ItemStack loadStack(CompoundTag tag, HolderLookup.Provider lookup) {
        if (tag == null || tag.isEmpty()) return ItemStack.EMPTY;
        return ItemStack.parse(lookup, tag).orElse(ItemStack.EMPTY);
    }

    private NbtUtil() { }
}
