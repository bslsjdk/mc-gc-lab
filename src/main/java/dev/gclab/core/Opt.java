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
 * <p>{@link #ENABLED} is {@code static final}, so the JIT folds the guard in each
 * mixin to a constant. That matters: the mixins are always applied, so if the
 * guard cost anything the baseline run would pay it too and the A/B would be
 * measuring the guard instead of the optimization.
 */
public final class Opt {

    private static final boolean ENABLED = Boolean.getBoolean("gclab.optimize");

    /** Names of optimizations that are compiled in. Keep this honest. */
    private static final String[] REGISTERED = {
        "voxelshape-move-cache"
    };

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