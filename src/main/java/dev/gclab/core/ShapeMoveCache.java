package dev.gclab.core;

import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Memoises {@link VoxelShape#move(double, double, double)}.
 *
 * <p>Collision scanning asks the same block shape for the same offset over and
 * over: two hundred mobs standing on the same stone floor produce two hundred
 * identical {@code move(0, -1, 0)} calls, and vanilla answers each one by
 * building a fresh {@code ArrayVoxelShape} plus three {@code OffsetDoubleList}s.
 * The allocation profile ranks exactly those classes near the top.
 *
 * <p>A shape is immutable, so returning an equal instance is not an
 * approximation — it is the same value. The cache is per thread (chunk workers
 * move shapes too), direct-mapped, and holds no strong reference to anything the
 * caller could mutate.
 *
 * <p>Hits and misses are counted, and the counts are printed when the run stops.
 * A cache that never hits would look like a win in the log while doing nothing,
 * so the numbers are checked instead of assumed.
 */
public final class ShapeMoveCache {

    private static final int SIZE = 512;
    private static final int MASK = SIZE - 1;

    private static final ThreadLocal<ShapeMoveCache> LOCAL =
            ThreadLocal.withInitial(ShapeMoveCache::new);

    private static long hits;
    private static long misses;

    private final VoxelShape[] keyShape = new VoxelShape[SIZE];
    private final double[] keyX = new double[SIZE];
    private final double[] keyY = new double[SIZE];
    private final double[] keyZ = new double[SIZE];
    private final VoxelShape[] value = new VoxelShape[SIZE];
    private int pending = -1;

    private ShapeMoveCache() {}

    /** @return the cached result, or {@code null} when this key has not been seen */
    public static VoxelShape get(VoxelShape shape, double x, double y, double z) {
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
        c.pending = slot;
        misses++;
        return null;
    }

    public static void put(VoxelShape shape, double x, double y, double z, VoxelShape result) {
        ShapeMoveCache c = LOCAL.get();
        int slot = c.pending;
        c.pending = -1;
        if (slot < 0) slot = c.slot(shape, x, y, z);
        c.keyShape[slot] = shape;
        c.keyX[slot] = x;
        c.keyY[slot] = y;
        c.keyZ[slot] = z;
        c.value[slot] = result;
    }

    private int slot(VoxelShape shape, double x, double y, double z) {
        int h = System.identityHashCode(shape);
        long bits = Double.doubleToLongBits(x) * 0x9E3779B97F4A7C15L
                ^ Double.doubleToLongBits(y) * 0xC2B2AE3D27D4EB4FL
                ^ Double.doubleToLongBits(z) * 0x165667B19E3779F9L;
        h = h * 31 + (int) (bits ^ (bits >>> 32));
        h ^= h >>> 15;
        return h & MASK;
    }

    public static long hits() { return hits; }

    public static long misses() { return misses; }

    public static void report() {
        long total = hits + misses;
        long rate = total == 0 ? 0 : hits * 1000 / total;
        System.out.println("[gclab] shape move cache hits=" + hits + " misses=" + misses
                + " hitRate=" + (rate / 10) + "." + (rate % 10) + "%");
    }
}