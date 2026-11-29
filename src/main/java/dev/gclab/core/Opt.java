package dev.gclab.core;

/**
 * Optimization switches.
 *
 * <p>Every optimization in this mod is behind a flag and defaults to off, so a CI
 * run can measure the same server twice — once untouched, once optimized — and the
 * comparison is the only evidence that is accepted.
 *
 * <p>{@link #registered()} lists what is actually wired in. It exists so a log
 * cannot claim an improvement that no code produced: if the list is empty, the A/B
 * difference is noise, not optimization. Each entry here has a measured A/B number
 * behind it, recorded in OPTIMIZATIONS.md.
 */
public final class Opt {

    private static final boolean ENABLED = Boolean.getBoolean("gclab.optimize");

    /** Names of optimizations that are compiled in. Keep this honest. */
    private static final String[] REGISTERED = {
        "voxelshape-move-cache",
        "shape-create-cache",
        "aabb-inflate-cache"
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