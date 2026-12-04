package dev.gclab.core;

import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Memoises {@link VoxelShape#move(double, double, double)} for whole-block
 * offsets.
 *
 * <p>Measured on a real server, not guessed: 8.2M whole-block {@code move} calls in
 * 2400 ticks and 53 fractional ones. Vanilla answers each of those by building a
 * fresh {@code ArrayVoxelShape}, three {@code OffsetDoubleList}s and the arrays
 * behind them, for a value it built a moment ago for a neighbouring entity.
 *
 * <p>Three rounds of measurement shaped this class, and each one changed the
 * design rather than the wording:
 *
 * <ol>
 *   <li>First attempt reported 1 hit in 14 lookups. The cache was fine; the depth
 *       counter was broken, because the hit path calls {@code setReturnValue} and
 *       therefore never runs the {@code @At("RETURN")} injector that was supposed
 *       to decrement it. Fixed by balancing the counter on the hit path.</li>
 *   <li>Then the hit rate sat at 83.6% with 1.3M misses per run, and a single-entry
 *       table could not say whether those were cold keys or keys that lost their
 *       slot. Misses are now split into {@code cold} (slot empty) and
 *       {@code conflict} (slot taken), printed at shutdown.</li>
 *   <li>The split answered the question: 2441 cold against 255302 conflict. The
 *       misses were collisions, not warmup, so the fix was associativity, not a
 *       longer measurement. Two ways took the hit rate to 96.8% and the roam
 *       allocation drop from 4.98% to 17.82% on the same workload.</li>
 * </ol>
 *
 * <p>Conflicts still outnumber cold misses by ~100x after two ways, so the table is
 * four-way now, with the same counter pair proving whether that was the right
 * response. If {@code conflict} does not fall, the next step is a bigger table
 * rather than more ways.
 *
 * <p>A shape is immutable, so returning an equal instance is not an approximation.
 * Per thread and bounded; only whole-block offsets are served, because those are
 * the ones that repeat.
 */
public final class ShapeMoveCache {

    private static final int BITS = Integer.getInteger("gclab.cache.shapeMoveBits", 11);
    private static final int SIZE = 1 << BITS;
    private static final int MASK = SIZE - 1;

    /** Entries per slot. Four, because conflicts still dominated after two. */
    private static final int WAYS = Integer.getInteger("gclab.cache.shapeMoveWays", 4);
    private static final int WAY_MASK = WAYS - 1;

    /** Offsets beyond this are rare; refusing them keeps the key small. */
    private static final int LIMIT = 1024;

    private static final ThreadLocal<ShapeMoveCache> LOCAL =
            ThreadLocal.withInitial(ShapeMoveCache::new);

    private static volatile long hits;
    private static volatile long misses;
    private static volatile long cold;
    private static volatile long conflict;

    private final VoxelShape[] keyShape = new VoxelShape[SIZE * WAYS];
    private final int[] keyX = new int[SIZE * WAYS];
    private final int[] keyY = new int[SIZE * WAYS];
    private final int[] keyZ = new int[SIZE * WAYS];
    private final VoxelShape[] value = new VoxelShape[SIZE * WAYS];

    /** Which way to evict next, per slot, so live keys rotate instead of thrashing one way. */
    private final byte[] next = new byte[SIZE];

    private ShapeMoveCache() {}

    public static boolean inRange(double x, double y, double z) {
        return x >= -LIMIT && x <= LIMIT
                && y >= -LIMIT && y <= LIMIT
                && z >= -LIMIT && z <= LIMIT;
    }

    /** @return the cached result, or {@code null} when this key has not been seen */
    public static VoxelShape get(VoxelShape shape, int x, int y, int z) {
        ShapeMoveCache c = LOCAL.get();
        int base = c.slot(shape, x, y, z) * WAYS;
        for (int w = 0; w < WAYS; w++) {
            int i = base + w;
            if (c.keyShape[i] == shape && c.keyX[i] == x && c.keyY[i] == y && c.keyZ[i] == z) {
                VoxelShape hit = c.value[i];
                if (hit != null) {
                    hits++;
                    return hit;
                }
            }
        }
        misses++;
        // Why a miss happened decides whether a bigger table is worth its bytes.
        // An empty slot is a key we simply had not seen yet; an occupied slot means
        // two live keys fought for the same slot and a larger table would keep both.
        boolean empty = true;
        for (int w = 0; w < WAYS; w++) {
            if (c.keyShape[base + w] != null) {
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

    public static void put(VoxelShape shape, int x, int y, int z, VoxelShape result) {
        if (result == null) return;
        ShapeMoveCache c = LOCAL.get();
        int slot = c.slot(shape, x, y, z);
        int base = slot * WAYS;
        for (int w = 0; w < WAYS; w++) {
            int i = base + w;
            if (c.keyShape[i] == shape && c.keyX[i] == x && c.keyY[i] == y && c.keyZ[i] == z) {
                c.value[i] = result;
                return;
            }
        }
        int w = c.next[slot] & WAY_MASK;
        c.next[slot] = (byte) ((w + 1) & WAY_MASK);
        int i = base + w;
        c.keyShape[i] = shape;
        c.keyX[i] = x;
        c.keyY[i] = y;
        c.keyZ[i] = z;
        c.value[i] = result;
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

    public static long coldMisses() { return cold; }

    public static long conflictMisses() { return conflict; }

    public static void report() {
        long h = hits;
        long m = misses;
        long total = h + m;
        long rate = total == 0 ? 0 : h * 1000 / total;
        System.out.println("[gclab] shape move cache hits=" + h + " misses=" + m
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
        return (long) SIZE * WAYS * 20 + SIZE;
    }
}