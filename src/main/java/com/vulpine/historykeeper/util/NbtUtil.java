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
        // NbtIo.writeCompressed already gzips; wrapping it in another GZIPOutputStream
        // would compress twice for no gain.
        try (ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            NbtIo.writeCompressed(tag, bos);
            return bos.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    public static CompoundTag fromBytes(byte[] data) {
        if (data == null || data.length == 0) return null;
        try (ByteArrayInputStream bis = new ByteArrayInputStream(data)) {
            return NbtIo.readCompressed(bis, NbtAccounter.unlimitedHeap());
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
