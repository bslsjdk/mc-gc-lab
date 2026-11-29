package dev.gclab.core;

import java.util.Locale;

/**
 * Per-phase allocation accounting fed by the mixins in {@code dev.gclab.mixin}.
 *
 * <p>Every entry point is allocation-free: a single TLAB counter read, a long
 * subtraction and an array store. Reporting allocates, but reporting happens
 * after the tick has been accounted, so it cannot pollute the number it prints.
 *
 * <p>Nesting is handled with a depth counter, because ticks nest (a passenger
 * ticking inside a vehicle, a chunk tick inside the level tick). Only the
 * outermost call of a given phase is measured, otherwise an inner exit would
 * close the window too early and the outer subtraction would double count.
 *
 * <p>The first three phases are disjoint slices of a tick and are summed into the
 * attributed total. {@code level_tick} contains them, so it is printed as its own
 * bracket and never added to that sum.
 */
public final class Phases {

    public static final int ENTITY = 0;
    public static final int BLOCK_ENTITY = 1;
    public static final int CHUNK_GEN = 2;
    public static final int LEVEL = 3;
    public static final int COUNT = 4;

    /** Phases that do not overlap each other and may be summed. */
    public static final int PRIMARY_COUNT = 3;

    public static final String[] NAMES = {"entity", "block_entity", "chunk_gen", "level_tick"};

    private static final long[] mark = new long[COUNT];
    private static final long[] acc = new long[COUNT];
    private static final long[] peak = new long[COUNT];
    private static final long[] total = new long[COUNT];
    private static final long[] calls = new long[COUNT];
    private static final int[] depth = new int[COUNT];
    private static final boolean[] attached = new boolean[COUNT];

    /** Average level-tick bytes per tick for the window that was printed last. */
    private static long lastWindowLevel;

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
     * @return total bytes attributed to the non-overlapping phases in this
     *         window, so the caller can report the remainder honestly instead of
     *         pretending every byte has a label
     */
    public static long printWindow(long ticks, long wholeTickBytes) {
        if (ticks <= 0) return 0;
        long attributed = 0;
        for (int i = 0; i < PRIMARY_COUNT; i++) {
            printPhase(i, ticks, wholeTickBytes, "");
            attributed += acc[i];
        }
        lastWindowLevel = acc[LEVEL] / ticks;
        // level_tick contains the phases above, so it is reported, not summed.
        printPhase(LEVEL, ticks, wholeTickBytes, " (contains the phases above)");
        return attributed;
    }

    private static void printPhase(int i, long ticks, long wholeTickBytes, String note) {
        long avg = acc[i] / ticks;
        long share = wholeTickBytes == 0 ? 0 : (acc[i] * 100) / wholeTickBytes;
        String missing = attached[i] ? "" : " (hook not attached)";
        System.out.printf(Locale.ROOT,
                "[gclab] phase %s avg=%d B/tick peak=%d B share=%d%% calls=%d%s%s%n",
                NAMES[i], avg, peak[i], share, calls[i], note, missing);
        acc[i] = 0;
        peak[i] = 0;
        calls[i] = 0;
    }

    /** Average level-tick bytes per tick for the window printed last. */
    public static long lastWindowLevel() { return lastWindowLevel; }

    public static String summaryLine(long ticks) {
        if (ticks <= 0) return "no phase data";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < COUNT; i++) {
            sb.append(NAMES[i]).append('=').append(total[i] / ticks).append("B ");
        }
        return sb.toString().trim();
    }
}