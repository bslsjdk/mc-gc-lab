package dev.gclab.core;

import net.minecraft.world.phys.AABB;

/**
 * Memoises {@link AABB#expandTowards(double, double, double)}.
 *
 * <p>Same family as {@link AabbInflateCache} and the same measured story: a pure
 * function of an immutable box plus a vector, called hundreds of thousands of times
 * per run with a small set of repeating arguments, allocating a fresh {@code AABB}
 * for each. Vanilla's own implementation allocates nothing when the vector is zero,
 * so this cache only ever sees the allocating case.
 *
 * <p>Two ways per slot and the same {@code cold}/{@code conflict} split as the other
 * two memos. The reason is not symmetry, it is the data: on {@code ShapeMoveCache}
 * the split showed 2441 cold against 255302 conflict misses, which meant the misses
 * were collisions rather than warmup and the fix was associativity. The same
 * question is asked here instead of assumed — if {@code conflict} stays high after
 * two ways, this table needs more ways; if {@code cold} dominates, it is already
 * as good as it gets and more entries would only cost memory.
 *
 * <p>Result of that question (run {@code 47408791059}): on flat ground the second way
 * is enough (93.1% hit rate, cold 1,364 vs conflict 116,319), but on real terrain it is
 * not (55.9%, cold 1,483 vs conflict 249,143). 99.4% of the misses on real terrain are
 * conflicts, which is the same signature {@code ShapeMoveCache} had before it went
 * 4-way, so the ways go up here too.
 *
 * <p>Measured, three builds, same 2400-tick real-terrain rig:
 *
 * <pre>
 * 2 ways x 1024 slots  hitRate 55.9%  cold 1,483  conflict 249,143
 * 4 ways x  512 slots  hitRate 60.0%  cold   648  conflict 217,254   (same 2048 entries)
 * 4 ways x 1024 slots  hitRate 61.7%  cold 1,433  conflict 190,219   (4096 entries, +162 KB)
 * </pre>
 *
 * <p>So associativity is worth something and table size is worth almost nothing: doubling
 * the entries bought 1.7 points for 162 KB per thread, and 99.25% of the remaining misses
 * are still conflicts. The working set is not 2048 keys, it is closer to "every box the
 * entity population produces", which no bounded table covers. This ships at 4 ways x 512
 * slots: it is the same 2048 entries as before, so it costs no heap, and it is 4.1 points
 * of hit rate better than 2 ways. The 4096-entry build was measured and rejected.
 *
 * <p>The honest conclusion is that this cache is at its useful limit and the next win on
 * real terrain is elsewhere (see the allocation census in OPTIMIZATIONS.md), not a bigger
 * version of this table.
 */
public final class AabbExpandCache {

    private static final int BITS = Integer.getInteger("gclab.cache.aabbExpandBits", 9);
    private static final int SIZE = 1 << BITS;
    private static final int MASK = SIZE - 1;

    private static final int WAYS = Integer.getInteger("gclab.cache.aabbExpandWays", 4);
    private static final int WAY_MASK = WAYS - 1;

    private static final ThreadLocal<AabbExpandCache> LOCAL =
            ThreadLocal.withInitial(AabbExpandCache::new);

    private static volatile long hits;
    private static volatile long misses;
    private static volatile long cold;
    private static volatile long conflict;

    private final double[] key = new double[SIZE * WAYS * 9];
    private final AABB[] value = new AABB[SIZE * WAYS];
    private final byte[] next = new byte[SIZE];

    private AabbExpandCache() {}

    public static AABB get(AABB box, double dx, double dy, double dz) {
        AabbExpandCache c = LOCAL.get();
        int base = c.slot(box, dx, dy, dz) * WAYS;
        double[] k = c.key;
        for (int w = 0; w < WAYS; w++) {
            int i = base + w;
            int b = i * 9;
            if (k[b] == box.minX && k[b + 1] == box.minY && k[b + 2] == box.minZ
                    && k[b + 3] == box.maxX && k[b + 4] == box.maxY && k[b + 5] == box.maxZ
                    && k[b + 6] == dx && k[b + 7] == dy && k[b + 8] == dz) {
                AABB hit = c.value[i];
                if (hit != null) {
                    hits++;
                    return hit;
                }
            }
        }
        misses++;
        boolean empty = true;
        for (int w = 0; w < WAYS; w++) {
            if (c.value[base + w] != null) {
                empty = false;
                break;
            }
        }
        if (empty) {
            cold++;
        } else {
            conflict++;
        }
        return null;
    }

    public static void put(AABB box, double dx, double dy, double dz, AABB result) {
        if (result == null) return;
        AabbExpandCache c = LOCAL.get();
        int slot = c.slot(box, dx, dy, dz);
        int base = slot * WAYS;
        double[] k = c.key;
        for (int w = 0; w < WAYS; w++) {
            int i = base + w;
            int b = i * 9;
            if (k[b] == box.minX && k[b + 1] == box.minY && k[b + 2] == box.minZ
                    && k[b + 3] == box.maxX && k[b + 4] == box.maxY && k[b + 5] == box.maxZ
                    && k[b + 6] == dx && k[b + 7] == dy && k[b + 8] == dz) {
                c.value[i] = result;
                return;
            }
        }
        int w = c.next[slot] & WAY_MASK;
        c.next[slot] = (byte) ((w + 1) & WAY_MASK);
        int i = base + w;
        int b = i * 9;
        k[b] = box.minX;
        k[b + 1] = box.minY;
        k[b + 2] = box.minZ;
        k[b + 3] = box.maxX;
        k[b + 4] = box.maxY;
        k[b + 5] = box.maxZ;
        k[b + 6] = dx;
        k[b + 7] = dy;
        k[b + 8] = dz;
        c.value[i] = result;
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

    public static long coldMisses() { return cold; }

    public static long conflictMisses() { return conflict; }

    public static void report() {
        long h = hits;
        long m = misses;
        long total = h + m;
        long rate = total == 0 ? 0 : h * 1000 / total;
        System.out.println("[gclab] aabb expand cache hits=" + h + " misses=" + m
                + " hitRate=" + (rate / 10) + "." + (rate % 10) + "%"
                + " cold=" + cold + " conflict=" + conflict
                + " ways=" + WAYS + " bits=" + BITS);
    }

    /**
     * Heap this cache holds per thread, in bytes.
     *
     * <p>Reported because a memo table is not free memory: it trades allocation
     * churn for resident bytes, and the whole point of this mod is a smaller
     * footprint on a small heap. Numbers here, not adjectives.
     */
    public static long footprintBytes() {
        return (long) SIZE * WAYS * 81 + SIZE;
    }
}