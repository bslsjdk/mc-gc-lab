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
 * <p>The same treatment that took {@code ShapeMoveCache} from 83.6% to 99.7% is
 * applied here: two ways per slot instead of one, and misses split into
 * {@code cold} (slot empty) and {@code conflict} (slot taken). Entry count and
 * footprint stay where they were — the bits dropped by one and the ways doubled —
 * because the point is to learn whether the misses are collisions, not to buy
 * memory. The counters are the experiment; if {@code conflict} does not fall, the
 * answer is no and the extra way comes back out.
 *
 * <p>Per thread and bounded: {@code inflate} is called from chunk worker threads as
 * well as the server thread.
 */
public final class AabbInflateCache {

    private static final int BITS = Integer.getInteger("gclab.cache.aabbInflateBits", 10);
    private static final int SIZE = 1 << BITS;
    private static final int MASK = SIZE - 1;

    private static final int WAYS = Integer.getInteger("gclab.cache.aabbInflateWays", 2);
    private static final int WAY_MASK = WAYS - 1;

    private static final ThreadLocal<AabbInflateCache> LOCAL =
            ThreadLocal.withInitial(AabbInflateCache::new);

    private static volatile long hits;
    private static volatile long misses;
    private static volatile long cold;
    private static volatile long conflict;

    private final double[] key = new double[SIZE * WAYS * 7];
    private final AABB[] value = new AABB[SIZE * WAYS];
    private final byte[] next = new byte[SIZE];

    private AabbInflateCache() {}

    public static AABB get(AABB box, double amount) {
        AabbInflateCache c = LOCAL.get();
        int base = c.slot(box, amount) * WAYS;
        double[] k = c.key;
        for (int w = 0; w < WAYS; w++) {
            int i = base + w;
            int kb = i * 7;
            if (k[kb] == box.minX && k[kb + 1] == box.minY && k[kb + 2] == box.minZ
                    && k[kb + 3] == box.maxX && k[kb + 4] == box.maxY && k[kb + 5] == box.maxZ
                    && k[kb + 6] == amount) {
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

    public static void put(AABB box, double amount, AABB result) {
        if (result == null) return;
        AabbInflateCache c = LOCAL.get();
        int slot = c.slot(box, amount);
        int base = slot * WAYS;
        double[] k = c.key;
        for (int w = 0; w < WAYS; w++) {
            int i = base + w;
            int kb = i * 7;
            if (k[kb] == box.minX && k[kb + 1] == box.minY && k[kb + 2] == box.minZ
                    && k[kb + 3] == box.maxX && k[kb + 4] == box.maxY && k[kb + 5] == box.maxZ
                    && k[kb + 6] == amount) {
                c.value[i] = result;
                return;
            }
        }
        int w = c.next[slot] & WAY_MASK;
        c.next[slot] = (byte) ((w + 1) & WAY_MASK);
        int i = base + w;
        int kb = i * 7;
        k[kb] = box.minX;
        k[kb + 1] = box.minY;
        k[kb + 2] = box.minZ;
        k[kb + 3] = box.maxX;
        k[kb + 4] = box.maxY;
        k[kb + 5] = box.maxZ;
        k[kb + 6] = amount;
        c.value[i] = result;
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

    public static long coldMisses() { return cold; }

    public static long conflictMisses() { return conflict; }

    public static void report() {
        long h = hits;
        long m = misses;
        long total = h + m;
        long rate = total == 0 ? 0 : h * 1000 / total;
        System.out.println("[gclab] aabb inflate cache hits=" + h + " misses=" + m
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
        return (long) SIZE * WAYS * 65 + SIZE;
    }
}