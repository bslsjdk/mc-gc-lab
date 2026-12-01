package dev.gclab.core;

import net.minecraft.world.phys.AABB;

/**
 * Memoises {@link AABB#inflate(double)}.
 *
 * <p>Third ranked allocation site on the real server once both shape caches are
 * on: 5.5% of samples. Collision scanning inflates an entity's box by the same
 * epsilon every tick, and every one of those calls builds a new {@code AABB}.
 *
 * <p>This is a memo of a pure function, not a guess: {@code inflate} reads only the
 * six coordinates of the receiver and the amount, and returns a new immutable box.
 * The key is therefore (six doubles of the receiver, amount) and the value is
 * whatever vanilla returned for that key. An equal bit pattern is the same input,
 * so a hit cannot produce a wrong box.
 *
 * <p>{@code AABB} is immutable — all six coordinates are final and nothing in
 * vanilla mutates one — so handing the same instance to several callers is the same
 * value, not a shared mutable state.
 *
 * <p>Per thread and direct-mapped: {@code inflate} is called from chunk worker
 * threads as well as the server thread, and a small fixed table keeps both the
 * footprint and the probe cost flat.
 */
public final class AabbInflateCache {

    private static final int BITS = Integer.getInteger("gclab.cache.aabbInflateBits", 11);
    private static final int SIZE = 1 << BITS;
    private static final int MASK = SIZE - 1;

    private static final ThreadLocal<AabbInflateCache> LOCAL =
            ThreadLocal.withInitial(AabbInflateCache::new);

    private static volatile long hits;
    private static volatile long misses;

    private final double[] key = new double[SIZE * 7];
    private final boolean[] used = new boolean[SIZE];
    private final AABB[] value = new AABB[SIZE];

    private AabbInflateCache() {}

    public static AABB get(AABB box, double amount) {
        AabbInflateCache c = LOCAL.get();
        int slot = c.slot(box, amount);
        if (!c.used[slot]) {
            misses++;
            return null;
        }
        int base = slot * 7;
        double[] k = c.key;
        if (k[base] == box.minX && k[base + 1] == box.minY && k[base + 2] == box.minZ
                && k[base + 3] == box.maxX && k[base + 4] == box.maxY && k[base + 5] == box.maxZ
                && k[base + 6] == amount) {
            AABB hit = c.value[slot];
            if (hit != null) {
                hits++;
                return hit;
            }
        }
        misses++;
        return null;
    }

    public static void put(AABB box, double amount, AABB result) {
        if (result == null) return;
        AabbInflateCache c = LOCAL.get();
        int slot = c.slot(box, amount);
        int base = slot * 7;
        double[] k = c.key;
        k[base] = box.minX;
        k[base + 1] = box.minY;
        k[base + 2] = box.minZ;
        k[base + 3] = box.maxX;
        k[base + 4] = box.maxY;
        k[base + 5] = box.maxZ;
        k[base + 6] = amount;
        c.used[slot] = true;
        c.value[slot] = result;
    }

    private int slot(AABB box, double amount) {
        long h = Double.doubleToLongBits(box.minX) * 0x9E3779B97F4A7C15L;
        h ^= Double.doubleToLongBits(box.minY) * 0xC2B2AE3D27D4EB4FL;
        h ^= Double.doubleToLongBits(box.minZ) * 0x165667B19E3779F9L;
        h ^= Double.doubleToLongBits(box.maxX) * 0x27D4EB2F165667C5L;
        h ^= Double.doubleToLongBits(box.maxY) * 0x85EBCA77C2B2AE63L;
        h ^= Double.doubleToLongBits(box.maxZ) * 0xD6E8FEB86659FD93L;
        h ^= Double.doubleToLongBits(amount) * 0xA0761D6478BD642FL;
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
        System.out.println("[gclab] aabb inflate cache hits=" + h + " misses=" + m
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