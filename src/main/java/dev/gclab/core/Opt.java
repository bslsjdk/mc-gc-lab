package dev.gclab.core;

/**
 * Optimization switches.
 *
 * <p>Every optimization in this mod is behind a flag and defaults to off, so a
 * CI run can measure the same server twice — once untouched, once optimized — and
 * the comparison is the only evidence that is accepted.
 *
 * <p>{@link #registered()} lists what is actually wired in. It exists so a log
 * cannot claim an improvement that no code produced: if the list is empty, the
 * A/B difference is noise, not optimization.
 *
 * <p>Empty on purpose right now. The voxelshape-move cache was measured on a real
 * server and rejected: only 14 whole-block {@code VoxelShape.move} calls happened
 * in 2400 ticks, 1 of them hit, and the run allocated 1.40% more than baseline.
 * The profile's 12.4% for that site comes from a few fractional-offset calls that
 * each build a large shape, not from many repeatable ones, so memoising it cannot
 * help. Keeping a dead optimization registered would turn the next A/B into a
 * claim without a cause.
 */
public final class Opt {

    private static final boolean ENABLED = Boolean.getBoolean("gclab.optimize");

    /** Names of optimizations that are compiled in. Keep this honest. */
    private static final String[] REGISTERED = {};

    private Opt() {}

    public static boolean enabled() { return ENABLED; }

    public static String[] registered() { return REGISTERED.clone(); }

    public static void report() {
        System.out.println("[gclab] optimize flag=" + ENABLED
                + " registered=" + REGISTERED.length
                + (REGISTERED.length == 0 ? " (none yet: A/B is informational)" : ""));
        for (String name : REGISTERED) {
            System.out.println("[gclab] optimize registered: " + name);
        }
    }
}