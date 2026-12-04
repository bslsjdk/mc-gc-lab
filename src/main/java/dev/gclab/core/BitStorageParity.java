package dev.gclab.core;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Proves {@link BitStorageFast} agrees with vanilla, on live data, before it is
 * allowed to answer anything.
 *
 * <p>Three modes, driven by {@code -Dgclab.bitstorage}:
 *
 * <ul>
 *   <li>{@code parity} — vanilla answers every call, and our arithmetic is computed
 *       and compared on every one. World state and the fingerprint cannot change,
 *       only the comparison runs. CI gates on this: {@code mismatches=0} and a call
 *       count large enough to mean something. A transcription error in bit
 *       arithmetic is silent and permanent otherwise.</li>
 *   <li>{@code fast} (default) — our answer is returned, except for indices with
 *       {@code (index & SAMPLE_MASK) == 0}, which still go through vanilla so the
 *       two can be compared. The sample rule is a pure function of the index, so
 *       both hooks agree without per-call state or a ThreadLocal on the hot path.
 *       Cheap enough to leave on in the shipped jar.</li>
 *   <li>{@code off} — the hook does nothing, not even a counter. Forced off whenever
 *       {@code gclab.optimize=false}, so the A/B baseline stays cold.</li>
 * </ul>
 *
 * <p>{@code calls} and {@code compared} are plain non-atomic counters: they sit on
 * the hottest read path in the server and exist only to prove the path was
 * exercised at all. Under contention they may undercount, which is fine.
 * {@code mismatches} is exact, and the first one is printed with the index and both
 * values.
 */
public final class BitStorageParity {

    public static final String MODE_PROPERTY = "gclab.bitstorage";

    /** Indices with {@code (index & SAMPLE_MASK) == 0} are answered by vanilla. */
    public static final int SAMPLE_MASK = 63;

    private static final String MODE = readMode();

    private static long calls;
    private static long compared;
    private static final AtomicLong MISMATCHES = new AtomicLong();
    private static volatile String firstMismatch;

    private BitStorageParity() {}

    private static String readMode() {
        // The A/B baseline sets -Dgclab.optimize=false and must stay cold. Without
        // this, the baseline run would also take the fast path and the comparison
        // would measure nothing.
        if (!Opt.enabled()) return "off";
        String v = System.getProperty(MODE_PROPERTY, "fast");
        v = v == null ? "fast" : v.trim().toLowerCase(Locale.ROOT);
        if (v.isEmpty()) v = "fast";
        return v;
    }

    public static String mode() { return MODE; }

    public static boolean parity() { return "parity".equals(MODE); }

    public static boolean fast() { return "fast".equals(MODE); }

    public static boolean off() { return "off".equals(MODE) || "false".equals(MODE); }

    /** Counts one call through the hook. */
    public static void called() {
        calls++;
    }

    /** @return true when this index must be answered by vanilla so the two can be compared */
    public static boolean sampled(int index) {
        return parity() || ((index & SAMPLE_MASK) == 0);
    }

    public static void compared() {
        compared++;
    }

    public static void mismatch(int index, int fast, int vanilla) {
        MISMATCHES.incrementAndGet();
        if (firstMismatch == null) {
            firstMismatch = "index=" + index + " fast=" + fast + " vanilla=" + vanilla;
            System.out.println("[gclab] BITSTORAGE MISMATCH " + firstMismatch);
        }
    }

    public static long calls() { return calls; }

    public static long comparedCount() { return compared; }

    public static long mismatches() { return MISMATCHES.get(); }

    public static void report() {
        System.out.printf(Locale.ROOT,
                "[gclab] bitstorage mode=%s calls=%d compared=%d sample_mask=%d mismatches=%d%s%n",
                MODE, calls, compared, SAMPLE_MASK, MISMATCHES.get(),
                firstMismatch == null ? "" : " first=" + firstMismatch);
    }
}