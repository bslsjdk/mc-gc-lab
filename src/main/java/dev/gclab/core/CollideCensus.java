package dev.gclab.core;

import java.util.Collection;
import java.util.Locale;

/**
 * How big is the collision workload, really?
 *
 * <p>Everything about the native kernel rests on one assumption: that a collision
 * query walks enough boxes to pay for a JNI crossing. The kernel is fast per box
 * and the earlier benchmark showed it loses badly per <em>call</em> (0.4-0.6x at
 * one entity), so the whole question reduces to a number nobody has measured yet:
 * how many shapes does a single {@code Shapes#collide} actually see in a running
 * world?
 *
 * <p>This counts it. Calls, shape counts per call, and the wall time spent inside
 * the method, so the report can state the native path's theoretical ceiling
 * instead of arguing about it. No behaviour change, no iteration of the
 * {@code Iterable} argument -- consuming it here would break the caller -- so the
 * shape count comes from {@code Collection#size()} and nothing else.
 *
 * <p>Buckets, not percentiles: a histogram is exact, costs one increment, and
 * cannot lie about a long tail the way an interpolated p90 can.
 */
public final class CollideCensus {

    private static final boolean ON = Boolean.getBoolean("gclab.census");

    private static final int[] EDGES = {1, 2, 3, 5, 9, 17, 33, 65, 129, 257, 1025};
    private static final long[] BUCKETS = new long[EDGES.length];

    private static long calls;
    private static long sizedCalls;
    private static long shapes;
    private static long maxShapes;
    private static long nanos;

    private static int depth;
    private static long enteredAt;

    private CollideCensus() {}

    public static boolean enabled() { return ON; }

    /** Called from the HEAD of {@code Shapes#collide}; must not touch the iterable. */
    public static void enter(Object iterable) {
        if (!ON) return;
        if (depth++ != 0) return;
        enteredAt = System.nanoTime();
        calls++;
        if (iterable instanceof Collection<?> c) {
            int n = c.size();
            sizedCalls++;
            shapes += n;
            if (n > maxShapes) maxShapes = n;
            int b = 0;
            while (b < EDGES.length - 1 && n >= EDGES[b + 1]) b++;
            BUCKETS[b]++;
        }
    }

    /** Called from the RETURN of {@code Shapes#collide}. */
    public static void exit() {
        if (!ON) return;
        if (--depth != 0) return;
        nanos += System.nanoTime() - enteredAt;
    }

    public static void report() {
        if (!ON) {
            System.out.println("[gclab] collide census off");
            return;
        }
        long tick = TickTimes.totalNanos();
        System.out.printf(Locale.ROOT,
                "[gclab] collide census calls=%d sized=%d shapes=%d avg=%.1f max=%d time_ms=%.1f tick_ms=%.1f share=%.2f%%%n",
                calls, sizedCalls, shapes,
                sizedCalls == 0 ? 0.0 : (double) shapes / sizedCalls,
                maxShapes, nanos / 1_000_000.0, tick / 1_000_000.0,
                tick == 0 ? 0.0 : nanos * 100.0 / tick);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < EDGES.length; i++) {
            if (BUCKETS[i] == 0) continue;
            String label = i == 0 ? "1"
                    : i == EDGES.length - 1 ? EDGES[i] + "+"
                    : EDGES[i] + "-" + (EDGES[i + 1] - 1);
            sb.append(' ').append(label).append(':').append(BUCKETS[i]);
        }
        System.out.println("[gclab] collide census shapes_per_call" + sb);
    }
}
