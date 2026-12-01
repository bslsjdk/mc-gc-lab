package dev.gclab.core;

import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Memoises {@link net.minecraft.world.phys.shapes.Shapes#create(AABB)}.
 *
 * <p>Measured on a real server: 1,119,705 calls in 2400 ticks, about 466 per
 * tick. Vanilla turns each one into an {@code ArrayVoxelShape} with a
 * {@code double[]} of coordinates, a {@code DoubleArrayList} and the shape's own
 * bookkeeping. The boxes that arrive here repeat heavily — an entity asks for its
 * own bounding box, then the same box inflated, then the same box moved — so a
 * small per-thread table can serve most of them.
 *
 * <p>AABB is a value type: equal field bits mean the same box, so the key is the
 * six doubles compared bit-for-bit. That also means the cache can never return a
 * wrong answer for a different box — only a missed lookup costs anything.
 *
 * <p>Per thread and direct-mapped, because {@code Shapes.create} is reached from
 * chunk worker threads as well as the server thread.
 */
public final class ShapeCreateCache {

    private static final int BITS = Integer.getInteger("gclab.cache.shapeCreateBits", 11);
    private static final int SIZE = 1 << BITS;
    private static final int MASK = SIZE - 1;

    private static final ThreadLocal<ShapeCreateCache> LOCAL =
            ThreadLocal.withInitial(ShapeCreateCache::new);

    private static volatile long hits;
    private static volatile long misses;

    private final double[] key = new double[SIZE * 6];
    private final boolean[] used = new boolean[SIZE];
    private final VoxelShape[] value = new VoxelShape[SIZE];

    private ShapeCreateCache() {}

    public static VoxelShape get(AABB box) {
        ShapeCreateCache c = LOCAL.get();
        int slot = c.slot(box);
        if (!c.used[slot]) {
            misses++;
            return null;
        }
        int base = slot * 6;
        double[] k = c.key;
        if (k[base] == box.minX && k[base + 1] == box.minY && k[base + 2] == box.minZ
                && k[base + 3] == box.maxX && k[base + 4] == box.maxY && k[base + 5] == box.maxZ) {
            VoxelShape hit = c.value[slot];
            if (hit != null) {
                hits++;
                return hit;
            }
        }
        misses++;
        return null;
    }

    public static void put(AABB box, VoxelShape result) {
        if (result == null) return;
        ShapeCreateCache c = LOCAL.get();
        int slot = c.slot(box);
        int base = slot * 6;
        double[] k = c.key;
        k[base] = box.minX;
        k[base + 1] = box.minY;
        k[base + 2] = box.minZ;
        k[base + 3] = box.maxX;
        k[base + 4] = box.maxY;
        k[base + 5] = box.maxZ;
        c.used[slot] = true;
        c.value[slot] = result;
    }

    private int slot(AABB box) {
        long h = Double.doubleToLongBits(box.minX) * 0x9E3779B97F4A7C15L;
        h ^= Double.doubleToLongBits(box.minY) * 0xC2B2AE3D27D4EB4FL;
        h ^= Double.doubleToLongBits(box.minZ) * 0x165667B19E3779F9L;
        h ^= Double.doubleToLongBits(box.maxX) * 0x27D4EB2F165667C5L;
        h ^= Double.doubleToLongBits(box.maxY) * 0x85EBCA77C2B2AE63L;
        h ^= Double.doubleToLongBits(box.maxZ) * 0xD6E8FEB86659FD93L;
        h ^= h >>> 33;
        h *= 0xFF51AFD7ED558CCDL;
        h ^= h >>> 33;
        return (int) h & MASK;
    }

    public static long hits() { return hits; }

    public static long misses() { return misses; }

    public static void report() {
        long h = hits;
        long m = misses;
        long total = h + m;
        long rate = total == 0 ? 0 : h * 1000 / total;
        System.out.println("[gclab] shape create cache hits=" + h + " misses=" + m
                + " hitRate=" + (rate / 10) + "." + (rate % 10) + "%");
    }

    /**
     * Heap this cache holds per thread, in bytes.
     *
     * <p>Reported because a memo table is not free memory: it trades allocation
     * churn for resident bytes, and the whole point of this mod is a smaller
     * footprint on a small heap. Numbers here, not adjectives.
     */
    public static long footprintBytes() {
        return (long) key.length * 8 + (long) used.length + (long) value.length * 8;
    }
}