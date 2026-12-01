package dev.gclab.core;

import it.unimi.dsi.fastutil.doubles.DoubleList;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Memoises {@link VoxelShape#getCoords(Direction.Axis)} on cube shapes.
 *
 * <p>This one is not about a shape being rebuilt, it is about the coordinate
 * list being rebuilt: on the measured server {@code OffsetDoubleList} and
 * {@code CubePointRange} together are <b>15.9% of all allocation samples</b>
 * (9.1% + 6.8%), and both are created almost exclusively by
 * {@code CubeVoxelShape#getCoords}, which returns
 * {@code new OffsetDoubleList(this.shape.getCoords(axis), offset)} on every call.
 * Collision scanning asks for the same axis of the same shape thousands of times
 * per tick and throws the list away immediately.
 *
 * <p>The returned list is a read-only view over immutable data: {@code CubePointRange}
 * is a range, {@code OffsetDoubleList} is that range plus a constant offset, and
 * nothing in vanilla writes through {@code DoubleList}. Handing the same instance to
 * several readers is therefore the same value, not shared mutable state.
 *
 * <p>Key is the identity of the shape plus the axis ordinal. Identity is the right
 * key here and not {@code equals}: a shape's coordinate list is a property of that
 * instance's geometry, two distinct shapes that compare equal are still distinct
 * objects, and identity hashing is free.
 *
 * <p>Per thread, direct-mapped, bounded. Cache worker threads call this too.
 */
public final class CoordsCache {

    private static final int BITS = Integer.getInteger("gclab.cache.coordsBits", 10);
    private static final int SIZE = 1 << BITS;
    private static final int MASK = SIZE - 1;

    private static final ThreadLocal<CoordsCache> LOCAL =
            ThreadLocal.withInitial(CoordsCache::new);

    private static volatile long hits;
    private static volatile long misses;

    private final VoxelShape[] keyShape = new VoxelShape[SIZE];
    private final byte[] keyAxis = new byte[SIZE];
    private final DoubleList[] value = new DoubleList[SIZE];

    private CoordsCache() {}

    /** @return the cached list, or {@code null} when this (shape, axis) is unseen */
    public static DoubleList get(VoxelShape shape, Direction.Axis axis) {
        CoordsCache c = LOCAL.get();
        int slot = c.slot(shape, axis);
        if (c.keyShape[slot] == shape && c.keyAxis[slot] == (byte) axis.ordinal()) {
            DoubleList hit = c.value[slot];
            if (hit != null) {
                hits++;
                return hit;
            }
        }
        misses++;
        return null;
    }

    public static void put(VoxelShape shape, Direction.Axis axis, DoubleList list) {
        if (list == null) return;
        CoordsCache c = LOCAL.get();
        int slot = c.slot(shape, axis);
        c.keyShape[slot] = shape;
        c.keyAxis[slot] = (byte) axis.ordinal();
        c.value[slot] = list;
    }

    private int slot(VoxelShape shape, Direction.Axis axis) {
        int h = System.identityHashCode(shape);
        h = h * 0x9E3779B1 + axis.ordinal() * 0x85EBCA6B;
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
        System.out.println("[gclab] shape coords cache hits=" + h + " misses=" + m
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
        return (long) keyShape.length * 8 + (long) keyAxis.length + (long) value.length * 8;
    }
}
