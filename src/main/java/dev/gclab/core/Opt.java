package dev.gclab.core;

/**
 * Optimization switches.
 *
 * <p>The optimizations are <b>on by default</b>, because the jar people download
 * from Releases should do something when they drop it into {@code mods/}. The A/B
 * measurement needs the opposite default, so CI passes the property explicitly:
 * the baseline run sets {@code -Dgclab.optimize=false} and the optimized run sets
 * {@code -Dgclab.optimize=true}, and the baseline assertions prove every cache
 * stayed cold.
 *
 * <p>{@link #registered()} lists what is actually wired in. It exists so a log
 * cannot claim an improvement that no code produced: if the list is empty, the A/B
 * difference is noise, not optimization. Each entry here has a measured A/B number
 * behind it, recorded in OPTIMIZATIONS.md.
 */
public final class Opt {

    private static final String PROPERTY = "gclab.optimize";

    private static final boolean ENABLED = readEnabled();

    /** Names of optimizations that are compiled in. Keep this honest. */
    private static final String[] REGISTERED = {
        "voxelshape-move-cache",
        "shape-create-cache",
        "aabb-inflate-cache",
        "shape-coords-cache",
        "aabb-expand-cache",
        "fluid-ticking-cache",
        "bitstorage-fast-get"
    };

    private Opt() {}

    private static boolean readEnabled() {
        String v = System.getProperty(PROPERTY);
        if (v == null) return true;
        v = v.trim();
        if (v.isEmpty()) return true;
        return Boolean.parseBoolean(v);
    }

    public static boolean enabled() { return ENABLED; }

    public static String[] registered() { return REGISTERED.clone(); }

    public static void report() {
        System.out.println("[gclab] optimize flag=" + ENABLED
                + (System.getProperty(PROPERTY) == null ? " (default: on)" : " (set explicitly)")
                + " registered=" + REGISTERED.length);
        for (String name : REGISTERED) {
            System.out.println("[gclab] optimize registered: " + name);
        }
    }
}