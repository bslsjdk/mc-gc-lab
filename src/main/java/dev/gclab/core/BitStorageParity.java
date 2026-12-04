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
 *   <li>{@code parity} — vanilla answers every call, our arithmetic is computed and
 *       compared on every one, and every call is counted. World state and the
 *       fingerprint cannot change, only the comparison runs. CI gates on this:
 *       {@code mismatches=0} and a call count large enough to mean something. A
 *       transcription error in bit arithmetic is silent and permanent otherwise.</li>
 *   <li>{@code fast} (default) — our answer is returned. Indices with
 *       {@code (index & SAMPLE_MASK) == 0} still go through vanilla and are compared,
 *       so drift cannot go unnoticed. Nothing is counted on the unsampled path: this
 *       method is called several million times per measured window, and a shared
 *       counter there would cost more than the check it replaces. The sample rule is
 *       a pure function of the index, so both hooks agree without per-call state.</li>
 *   <li>{@code off} — the hook returns immediately. Forced off whenever
 *       {@code gclab.optimize=false}, so the A/B baseline stays cold.</li>
 * </ul>
 *
 * <p>Report shapes differ on purpose, so a log cannot be read as proof of work that
 * did not happen: {@code off} prints {@code calls=0}, {@code parity} prints the full
 * call count, {@code fast} prints only the sampled count — the number it actually
 * measured.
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

    /** Counts one call. Only called in parity mode, where the total is the point. */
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
        String tail = firstMismatch == null ? "" : " first=" + firstMismatch;
        if (fast()) {
            System.out.printf(Locale.ROOT,
                    "[gclab] bitstorage mode=fast compared=%d sample_mask=%d mismatches=%d%s%n",
                    compared, SAMPLE_MASK, MISMATCHES.get(), tail);
            return;
        }
        System.out.printf(Locale.ROOT,
                "[gclab] bitstorage mode=%s calls=%d compared=%d sample_mask=%d mismatches=%d%s%n",
                MODE, calls, compared, SAMPLE_MASK, MISMATCHES.get(), tail);
    }
}