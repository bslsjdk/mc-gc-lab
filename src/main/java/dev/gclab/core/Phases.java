package dev.gclab.core;

import java.util.Locale;

/**
 * Per-phase allocation accounting fed by the mixins in {@code dev.gclab.mixin}.
 *
 * <p>Every entry point is allocation-free: a single TLAB counter read, a long
 * subtraction and an array store. Reporting allocates, but reporting happens
 * after the tick has been accounted, so it cannot pollute the number it prints.
 *
 * <p>Nesting is handled with a depth counter, because entity ticks nest (a
 * passenger ticking inside a vehicle). Only the outermost call is measured,
 * otherwise an inner exit would close the window too early and the outer
 * subtraction would double count.
 */
public final class Phases {

    public static final int ENTITY = 0;
    public static final int BLOCK_ENTITY = 1;
    public static final int CHUNK_GEN = 2;
    public static final int COUNT = 3;

    public static final String[] NAMES = {"entity", "block_entity", "chunk_gen"};

    private static final long[] mark = new long[COUNT];
    private static final long[] acc = new long[COUNT];
    private static final long[] peak = new long[COUNT];
    private static final long[] total = new long[COUNT];
    private static final long[] calls = new long[COUNT];
    private static final int[] depth = new int[COUNT];
    private static final boolean[] attached = new boolean[COUNT];

    private static volatile boolean active;

    private Phases() {}

    public static void setActive(boolean value) { active = value; }

    public static boolean isActive() { return active; }

    /** Called from a mixin's static initialiser, which runs when the target class loads. */
    public static void attach(int phase) {
        if (attached[phase]) return;
        attached[phase] = true;
        System.out.println("[gclab] hook attached: " + NAMES[phase]);
    }

    public static boolean isAttached(int phase) { return attached[phase]; }

    public static int attachedCount() {
        int n = 0;
        for (boolean b : attached) if (b) n++;
        return n;
    }

    public static void enter(int phase) {
        if (!active) return;
        if (depth[phase]++ == 0) {
            mark[phase] = Alloc.bytes();
        }
    }

    public static void exit(int phase) {
        if (!active) return;
        if (depth[phase] == 0) return;
        if (--depth[phase] != 0) return;

        long now = Alloc.bytes();
        long delta = now - mark[phase];
        calls[phase]++;
        if (delta <= 0) return;
        acc[phase] += delta;
        total[phase] += delta;
        if (delta > peak[phase]) peak[phase] = delta;
    }

    /**
     * Prints one line per phase and resets the window counters.
     *
     * @return total bytes attributed to the hooked phases in this window, so the
     *         caller can report the unattributed remainder honestly instead of
     *         pretending every byte has a label
     */
    public static long printWindow(long ticks, long wholeTickBytes) {
        if (ticks <= 0) return 0;
        long attributed = 0;
        for (int i = 0; i < COUNT; i++) {
            long avg = acc[i] / ticks;
            long share = wholeTickBytes == 0 ? 0 : (acc[i] * 100) / wholeTickBytes;
            String note = attached[i] ? "" : " (hook not attached)";
            System.out.printf(Locale.ROOT,
                    "[gclab] phase %s avg=%d B/tick peak=%d B share=%d%% calls=%d%s%n",
                    NAMES[i], avg, peak[i], share, calls[i], note);
            attributed += acc[i];
            acc[i] = 0;
            peak[i] = 0;
            calls[i] = 0;
        }
        return attributed;
    }

    public static String summaryLine(long ticks) {
        if (ticks <= 0) return "no phase data";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < COUNT; i++) {
            sb.append(NAMES[i]).append('=').append(total[i] / ticks).append("B ");
        }
        return sb.toString().trim();
    }
}