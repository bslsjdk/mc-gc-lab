package dev.gclab.core;

import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Memoises {@link VoxelShape#move(double, double, double)} for block-aligned
 * offsets.
 *
 * <p>The JFR call-path view ranks this as the single largest allocation source in
 * a real server tick: {@code VoxelShape.move} 12.4% of samples and the
 * {@code CubeVoxelShape.getCoords} it calls another 7.5%. Every entity that
 * stands on a floor asks the same block positions for the same collision shape
 * every tick, and vanilla answers each request by building a fresh
 * {@code ArrayVoxelShape}, three {@code OffsetDoubleList}s and the arrays behind
 * them. With two hundred mobs on the same floor that is the same value rebuilt
 * tens of thousands of times per second.
 *
 * <p>A shape is immutable, so handing back an equal instance is not an
 * approximation — it is the same value. The cache is per thread (chunk workers
 * move shapes too), direct-mapped and bounded, and it is only consulted when all
 * three offsets are whole numbers. Fractional offsets come from entity motion,
 * where the key never repeats; skipping them there means the cache can never be
 * slower than vanilla, only faster.
 *
 * <p>Hits and misses are counted and printed at shutdown. A cache that never
 * hits would look like a win in a log while doing nothing, so CI asserts the
 * counter, not the intention.
 */
public final class ShapeMoveCache {

    /** 2^12 = 4096 slots, roughly 1 MB per thread. */
    private static final int BITS = Integer.getInteger("gclab.cache.shapeMoveBits", 12);
    private static final int SIZE = 1 << BITS;
    private static final int MASK = SIZE - 1;

    /** Block offsets outside this range are not worth a slot; they are rare. */
    private static final int LIMIT = 512;

    private static final ThreadLocal<ShapeMoveCache> LOCAL =
            ThreadLocal.withInitial(ShapeMoveCache::new);

    private static volatile long hits;
    private static volatile long misses;

    private final VoxelShape[] keyShape = new VoxelShape[SIZE];
    private final int[] keyX = new int[SIZE];
    private final int[] keyY = new int[SIZE];
    private final int[] keyZ = new int[SIZE];
    private final VoxelShape[] value = new VoxelShape[SIZE];

    private ShapeMoveCache() {}

    public static boolean inRange(double x, double y, double z) {
        return x >= -LIMIT && x <= LIMIT
                && y >= -LIMIT && y <= LIMIT
                && z >= -LIMIT && z <= LIMIT;
    }

    /** @return the cached result, or {@code null} when this key has not been seen */
    public static VoxelShape get(VoxelShape shape, int x, int y, int z) {
        ShapeMoveCache c = LOCAL.get();
        int slot = c.slot(shape, x, y, z);
        if (c.keyShape[slot] == shape
                && c.keyX[slot] == x && c.keyY[slot] == y && c.keyZ[slot] == z) {
            VoxelShape hit = c.value[slot];
            if (hit != null) {
                hits++;
                return hit;
            }
        }
        misses++;
        return null;
    }

    public static void put(VoxelShape shape, int x, int y, int z, VoxelShape result) {
        if (result == null) return;
        ShapeMoveCache c = LOCAL.get();
        int slot = c.slot(shape, x, y, z);
        c.keyShape[slot] = shape;
        c.keyX[slot] = x;
        c.keyY[slot] = y;
        c.keyZ[slot] = z;
        c.value[slot] = result;
    }

    private int slot(VoxelShape shape, int x, int y, int z) {
        int h = System.identityHashCode(shape);
        h = h * 0x9E3779B1 + x * 0x85EBCA6B;
        h = h * 0xC2B2AE35 + y * 0x27D4EB2F;
        h = h * 0x165667B1 + z * 0x9E3779B1;
        h ^= h >>> 15;
        h *= 0x2545F491;
        h ^= h >>> 13;
        return h & MASK;
    }

    public static long hits() { return hits; }

    public static long misses() { return misses; }

    public static void report() {
        long h = hits;
        long m = misses;
        long total = h + m;
        long rate = total == 0 ? 0 : h * 1000 / total;
        System.out.println("[gclab] shape move cache hits=" + h + " misses=" + m
                + " hitRate=" + (rate / 10) + "." + (rate % 10) + "%");
    }
}