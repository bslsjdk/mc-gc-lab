package dev.gclab.core;

import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Memoises {@link VoxelShape#move(double, double, double)} for whole-block
 * offsets.
 *
 * <p>Measured on a real server, not guessed: 8,203,305 whole-block
 * {@code move} calls in 2400 ticks (about 3400 per tick) and 53 fractional ones.
 * Vanilla answers each of those calls by building a fresh
 * {@code ArrayVoxelShape}, three {@code OffsetDoubleList}s and the arrays behind
 * them, for a value that is almost always identical to one it built a moment ago
 * for a neighbouring entity.
 *
 * <p>The first attempt at this cache was reported as useless — 1 hit in 14
 * lookups. That measurement was wrong, and wrong for a reason worth recording:
 * the hit path called {@code CallbackInfoReturnable.setReturnValue}, which returns
 * from the method immediately and therefore never runs the {@code @At("RETURN")}
 * injector. The depth counter that the return injector was supposed to decrement
 * never went back down, so every call after the first hit was skipped. The cache
 * was not useless, the bookkeeping was broken. The fix is to balance the depth
 * counter manually on the hit path, because that path is the one that skips the
 * return injector.
 *
 * <p>Second fix, from the numbers rather than from a guess: with one entry per
 * slot the hit rate sat at 83.6% while 1.3M lookups per 2400 ticks still missed.
 * A direct-mapped table cannot tell a cold key from a key that lost its slot to a
 * neighbour, and those two need opposite responses — one wants more warmup, the
 * other wants a bigger or more associative table. So misses are now split into
 * {@code cold} (slot was empty) and {@code conflict} (slot was taken) and printed
 * at shutdown, and the table is two-way so the common conflict is absorbed.
 *
 * <p>A shape is immutable, so returning an equal instance is not an approximation.
 * The cache is per thread and bounded; it only serves whole-block offsets, because
 * those are the ones that repeat.
 */
public final class ShapeMoveCache {

    private static final int BITS = Integer.getInteger("gclab.cache.shapeMoveBits", 12);
    private static final int SIZE = 1 << BITS;
    private static final int MASK = SIZE - 1;

    /** Entries per slot. Two absorbs the collision that dominated the misses. */
    private static final int WAYS = 2;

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

    /** Which way to evict next, per slot, so two live keys alternate instead of thrashing. */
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
        if (c.keyShape[base] == null && c.keyShape[base + 1] == null) {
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
        int w = c.next[slot] & 1;
        c.next[slot] = (byte) (1 - w);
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
