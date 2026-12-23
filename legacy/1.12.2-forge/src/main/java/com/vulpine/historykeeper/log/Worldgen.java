package com.vulpine.historykeeper.log;

import net.minecraft.world.World;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraft.world.gen.IChunkGenerator;
import net.minecraftforge.fml.common.IWorldGenerator;
import net.minecraftforge.fml.common.registry.GameRegistry;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Random;

/**
 * Knows when a chunk is being decorated. Decoration spills into neighbouring chunks that are
 * already finished, and without this those blocks would be logged under whoever happened to act
 * last. The populate event opens a chunk; the generator with the highest weight, which Forge runs
 * after all other mods' generators, closes it. Server thread only.
 */
public final class Worldgen implements IWorldGenerator {
    private static final Deque<Long> OPEN = new ArrayDeque<>();

    public static void register() {
        GameRegistry.registerWorldGenerator(new Worldgen(), Integer.MAX_VALUE);
    }

    public static boolean running() { return !OPEN.isEmpty(); }

    static void begin(int cx, int cz) { OPEN.push(key(cx, cz)); }

    /** Generation never spans ticks, so anything still open was cut short by an error. */
    static void reset() { OPEN.clear(); }

    @Override
    public void generate(Random random, int cx, int cz, World world, IChunkGenerator generator, IChunkProvider provider) {
        long key = key(cx, cz);
        if (!OPEN.contains(key)) return; // a generator that posts no populate event
        while (OPEN.pop() != key) { /* chunks inside this one that never finished */ }
    }

    private static long key(int cx, int cz) { return ((long) cx << 32) | (cz & 0xffffffffL); }

    private Worldgen() { }
}
