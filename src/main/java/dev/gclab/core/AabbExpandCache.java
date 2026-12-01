package dev.gclab.core;

import net.minecraft.world.phys.AABB;

/**
 * Memoises {@link AABB#expandTowards(double, double, double)}.
 *
 * <p>{@code AABB} is the #1 allocating class on the measured server (9.5–14.1% of
 * samples depending on run). {@code inflate} is already cached; {@code expandTowards}
 * is the next site in the same family and the same shape of problem: entity motion
 * asks for "this box, grown by this vector" every tick, and every call builds a new
 * immutable box for a value that repeats across entities standing in the same place.
 *
 * <p>Pure function of the receiver's six coordinates plus the three deltas, so the
 * key is those nine doubles compared bit-for-bit and the value is whatever vanilla
 * returned for that key. {@code AABB} is immutable, so sharing an instance is
 * sharing a value.
 *
 * <p>The all-zero delta is deliberately not cached: vanilla returns {@code this} in
 * that case and allocates nothing, so caching it would only add a lookup.
 */
public final class AabbExpandCache {

    private static final int BITS = Integer.getInteger("gclab.cache.aabbExpandBits", 11);
    private static final int SIZE = 1 << BITS;
    private static final int MASK = SIZE - 1;

    private static final ThreadLocal<AabbExpandCache> LOCAL =
            ThreadLocal.withInitial(AabbExpandCache::new);

    private static volatile long hits;
    private static volatile long misses;

    private final double[] key = new double[SIZE * 9];
    private final boolean[] used = new boolean[SIZE];
    private final AABB[] value = new AABB[SIZE];

    private AabbExpandCache() {}

    public static AABB get(AABB box, double dx, double dy, double dz) {
        AabbExpandCache c = LOCAL.get();
        int slot = c.slot(box, dx, dy, dz);
        if (!c.used[slot]) {
            misses++;
            return null;
        }
        int b = slot * 9;
        double[] k = c.key;
        if (k[b] == box.minX && k[b + 1] == box.minY && k[b + 2] == box.minZ
                && k[b + 3] == box.maxX && k[b + 4] == box.maxY && k[b + 5] == box.maxZ
                && k[b + 6] == dx && k[b + 7] == dy && k[b + 8] == dz) {
            AABB hit = c.value[slot];
            if (hit != null) {
                hits++;
                return hit;
            }
        }
        misses++;
        return null;
    }

    public static void put(AABB box, double dx, double dy, double dz, AABB result) {
        if (result == null) return;
        AabbExpandCache c = LOCAL.get();
        int slot = c.slot(box, dx, dy, dz);
        int b = slot * 9;
        double[] k = c.key;
        k[b] = box.minX;
        k[b + 1] = box.minY;
        k[b + 2] = box.minZ;
        k[b + 3] = box.maxX;
        k[b + 4] = box.maxY;
        k[b + 5] = box.maxZ;
        k[b + 6] = dx;
        k[b + 7] = dy;
        k[b + 8] = dz;
        c.used[slot] = true;
        c.value[slot] = result;
    }

    private int slot(AABB box, double dx, double dy, double dz) {
        long h = Double.doubleToLongBits(box.minX) * 0x9E3779B97F4A7C15L;
        h ^= Double.doubleToLongBits(box.minY) * 0xC2B2AE3D27D4EB4FL;
        h ^= Double.doubleToLongBits(box.minZ) * 0x165667B19E3779F9L;
        h ^= Double.doubleToLongBits(box.maxX) * 0x27D4EB2F165667C5L;
        h ^= Double.doubleToLongBits(box.maxY) * 0x85EBCA77C2B2AE63L;
        h ^= Double.doubleToLongBits(box.maxZ) * 0xD6E8FEB86659FD93L;
        h ^= Double.doubleToLongBits(dx) * 0x9E3779B97F4A7C15L;
        h ^= Double.doubleToLongBits(dy) * 0xC2B2AE3D27D4EB4FL;
        h ^= Double.doubleToLongBits(dz) * 0x165667B19E3779F9L;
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
        System.out.println("[gclab] aabb expand cache hits=" + h + " misses=" + m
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
