package dev.gclab.core;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Off-heap {@code int} table backed by a shared {@link MemorySegment}. The GC
 * never traces these bytes: they live outside the Java heap, are not visited by
 * marking, and do not show up in per-thread TLAB accounting.
 *
 * <p>This is the T5 escape hatch. It is deliberately strict: when the platform
 * cannot provide the FFM allocator, {@link #requireAvailable()} throws instead of
 * silently falling back to an on-heap array.
 */
public final class OffHeapBlockIds implements AutoCloseable {
    private static final ValueLayout.OfInt INT = ValueLayout.JAVA_INT;

    private final Arena arena;
    private final MemorySegment segment;
    private final int length;

    public OffHeapBlockIds(int[] source) {
        requireAvailable();
        this.length = source.length;
        this.arena = Arena.ofShared();
        this.segment = arena.allocate((long) length * INT.byteSize(), INT.byteAlignment());
        MemorySegment.copy(source, 0, segment, INT, 0, length);
    }

    public int length() { return length; }

    public int get(int index) { return segment.get(INT, (long) index * INT.byteSize()); }

    /** Fold every id; steady state allocates nothing because it never boxes. */
    public double sum() {
        long acc = 0;
        for (int i = 0; i < length; i++) acc += segment.get(INT, (long) i * INT.byteSize());
        return acc;
    }

    /** Bytes held outside the Java heap. */
    public long offHeapBytes() { return (long) length * INT.byteSize(); }

    @Override
    public void close() { arena.close(); }

    /**
     * Trial allocation in a throw-away arena. Returns false on platforms where
     * the FFM memory-access API is unavailable (for example Android's ART).
     */
    public static boolean supported() {
        try (Arena probe = Arena.ofConfined()) {
            MemorySegment s = probe.allocate(8);
            s.set(ValueLayout.JAVA_LONG, 0, 1L);
            return s.get(ValueLayout.JAVA_LONG, 0) == 1L;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Loud failure for the feature-flag path: no silent on-heap fallback. */
    public static void requireAvailable() {
        if (!supported()) {
            throw new IllegalStateException(
                    "gclab FFM bridge requested but java.lang.foreign memory access is unavailable "
                            + "on this runtime (heap=" + Runtime.getRuntime().maxMemory()
                            + "); refusing to fall back to an allocating path");
        }
    }
}