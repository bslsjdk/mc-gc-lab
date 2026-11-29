package dev.gclab.core;

/**
 * Optimization switches.
 *
 * <p>Every optimization in this mod is behind a flag and defaults to off, so a
 * CI run can measure the same server twice — once untouched, once optimized —
 * and the comparison is the only evidence that is accepted. A change that cannot
 * show a lower bytes-per-tick number with the flag on is not an optimization, it
 * is just extra code.
 */
public final class Opt {
    private static final boolean ENABLED = Boolean.getBoolean("gclab.optimize");

    private Opt() {}

    public static boolean enabled() { return ENABLED; }
}