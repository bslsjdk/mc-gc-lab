package dev.gclab.core;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.List;
import java.util.Locale;
import javax.management.Notification;
import javax.management.NotificationEmitter;
import javax.management.NotificationListener;
import javax.management.openmbean.CompositeData;

/**
 * Tick duration and GC pause statistics for the measured window.
 *
 * <p>Allocation in bytes per tick is the thing this project optimises, but it is
 * not the thing a player feels. A tick that allocates little and still pauses for
 * 40 ms because a young collection landed inside it is a stutter. So the probe
 * records the wall time of every measured tick in a ring buffer and reports p50,
 * p99 and max, and a notification listener on the garbage collectors accumulates
 * pause count, total pause time and the longest single pause.
 *
 * <p>Percentiles are computed by copying the window into a scratch array and
 * sorting it, at report time only — never per tick. The ring is fixed size, so a
 * long run keeps the most recent window rather than growing without bound.
 *
 * <p>The numbers are reset at the same boundary the allocation accounting starts,
 * so a run's p99 and its B/tick describe the same ticks. Warmup ticks that
 * allocate chunk meshes and light a world are not part of either.
 */
public final class TickTimes {

    private static final int CAP = 1 << 14;
    private static final int MASK = CAP - 1;

    private static final long[] RING = new long[CAP];
    private static final long[] SCRATCH = new long[CAP];
    private static int head;
    private static int size;

    private static volatile long gcCount;
    private static volatile long gcTotalNanos;
    private static volatile long gcMaxNanos;

    private static boolean installed;

    private TickTimes() {}

    /** Attaches the GC listener. Safe to call more than once. */
    public static synchronized void install() {
        if (installed) return;
        installed = true;
        try {
            List<GarbageCollectorMXBean> beans = ManagementFactory.getGarbageCollectorMXBeans();
            for (GarbageCollectorMXBean bean : beans) {
                if (!(bean instanceof NotificationEmitter emitter)) continue;
                NotificationListener listener = (Notification n, Object handback) -> {
                    // The notification type is version- and vendor-dependent
                    // ("com.sun.management.gc.notification" on HotSpot). Match on
                    // the payload instead of the name: anything carrying gcInfo is
                    // a collection, and anything that does not is ignored.
                    Object data = n.getUserData();
                    if (!(data instanceof CompositeData cd)) return;
                    Object info = cd.get("gcInfo");
                    if (!(info instanceof CompositeData gc)) return;
                    Object duration = gc.get("duration");
                    if (!(duration instanceof Number num)) return;
                    long nanos = num.longValue() * 1_000_000L;
                    gcCount++;
                    gcTotalNanos += nanos;
                    if (nanos > gcMaxNanos) gcMaxNanos = nanos;
                };
                emitter.addNotificationListener(listener, null, null);
            }
        } catch (Throwable t) {
            // Statistics are a nicety; never let them take the measurement down.
            System.out.println("[gclab] gc pause listener unavailable: " + t);
        }
    }

    public static void record(long nanos) {
        RING[head] = nanos;
        head = (head + 1) & MASK;
        if (size < CAP) size++;
    }

    public static synchronized void reset() {
        head = 0;
        size = 0;
        gcCount = 0;
        gcTotalNanos = 0;
        gcMaxNanos = 0;
    }

    private static long[] sorted() {
        int n = size;
        if (n == 0) return new long[0];
        System.arraycopy(RING, 0, SCRATCH, 0, n);
        java.util.Arrays.sort(SCRATCH, 0, n);
        long[] out = new long[n];
        System.arraycopy(SCRATCH, 0, out, 0, n);
        return out;
    }

    private static long pct(long[] sorted, int percent) {
        if (sorted.length == 0) return 0;
        int i = (int) ((long) sorted.length * percent / 100);
        if (i >= sorted.length) i = sorted.length - 1;
        return sorted[i];
    }

    private static double ms(long nanos) {
        return nanos / 1_000_000.0;
    }

    /**
     * Progress line, cumulative since {@link #reset()}.
     *
     * <p>Cumulative on purpose: a per-report slice of 200 ticks is too short for a
     * p99 to mean anything, and the ring holds the whole measured run anyway. The
     * final {@link #summaryLine()} therefore describes exactly the ticks whose
     * allocation was counted, which is what makes the two numbers comparable.
     */
    public static synchronized void reportWindow() {
        long[] s = sorted();
        if (s.length == 0) return;
        System.out.printf(Locale.ROOT,
                "[gclab] ticktime sofar n=%d p50=%.2fms p99=%.2fms max=%.2fms%n",
                s.length, ms(pct(s, 50)), ms(pct(s, 99)), ms(s[s.length - 1]));
        long c = gcCount;
        if (c > 0) {
            System.out.printf(Locale.ROOT,
                    "[gclab] gc sofar pauses=%d total=%.1fms max=%.2fms avg=%.2fms%n",
                    c, ms(gcTotalNanos), ms(gcMaxNanos), ms(gcTotalNanos) / c);
        }
    }

    /** Final line, describing the whole measured run. */
    public static synchronized String summaryLine() {
        long[] s = sorted();
        if (s.length == 0) return "ticktime=none";
        return String.format(Locale.ROOT,
                "ticktime n=%d p50=%.2fms p99=%.2fms max=%.2fms gc_pauses=%d gc_total=%.1fms gc_max=%.2fms",
                s.length, ms(pct(s, 50)), ms(pct(s, 99)), ms(s[s.length - 1]),
                gcCount, ms(gcTotalNanos), ms(gcMaxNanos));
    }

    /** Total wall time of every recorded tick, for share-of-tick arithmetic. */
    public static synchronized long totalNanos() {
        long sum = 0;
        for (int i = 0; i < size; i++) sum += RING[i];
        return sum;
    }

    /** Accumulated pause time is what turns an allocation rate into a stutter. */
    public static synchronized long gcTotalMillis() {
        return gcTotalNanos / 1_000_000L;
    }
}