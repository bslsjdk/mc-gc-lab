package dev.gclab.core;

import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Memoises {@link VoxelShape#move(double, double, double)}.
 *
 * <p>Collision scanning asks the same block shape for the same offset over and
 * over: mobs standing on the same stone floor all request {@code move(0,-1,0)},
 * and vanilla answers each one by building a fresh {@code ArrayVoxelShape}, three
 * {@code OffsetDoubleList}s, a {@code double[]} and a {@code int[]}. The JFR
 * profile ranks exactly those classes inside the top fifteen by sample count,
 * which is why this is the first optimization instead of a guess.
 *
 * <p>A shape is immutable, so returning an equal instance is not an
 * approximation — it is the same value. The cache is per thread (chunk workers
 * move shapes too), direct-mapped, and holds no reference the caller can mutate.
 *
 * <p>Hits and misses are counted and printed when the run stops. A cache that
 * never hits would look like a win in a log while doing nothing, so the numbers
 * are asserted, not assumed.
 */
public final class ShapeMoveCache {

    private static final int SIZE = Integer.getInteger("gclab.cache.shapeMove", 4096);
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
        if (result == null) return;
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
        long bits = Double.doubleToLongBits(x) * 0x9E3779B97F4A7C15L
                ^ Double.doubleToLongBits(y) * 0xC2B2AE3D27D4EB4FL
                ^ Double.doubleToLongBits(z) * 0x165667B19E3779F9L;
        int h = System.identityHashCode(shape) * 31 + (int) (bits ^ (bits >>> 32));
        h ^= h >>> 15;
        h *= 0x85EBCA6B;
        h ^= h >>> 13;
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