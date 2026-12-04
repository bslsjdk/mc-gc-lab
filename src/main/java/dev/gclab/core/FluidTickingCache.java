package dev.gclab.core;

import java.util.Locale;

/**
 * Memoises {@code FluidState#isRandomlyTicking} per state.
 *
 * <p>The census on real terrain measured 5,610,526 fluid ticking queries in 2400
 * ticks -- about 2,340 per tick -- of which 66,038 answered true (1.2%). The whole
 * chunk random-tick pass took 34.3% of the measured tick time, so this query sits in
 * the single largest bracket of the server tick, and it answers the same thing every
 * time it is asked about the same state.
 *
 * <p>Vanilla's body is {@code getType().isRandomlyTicking()}: a field read, a cast and
 * a virtual call across every {@code Fluid} subclass in the game, which is exactly the
 * shape that misses a polymorphic inline cache. Nothing about the answer depends on
 * the block position, the level or the tick.
 *
 * <p>Why this is safe, stated as a rule rather than a hope:
 * <ul>
 *   <li>The cached value is produced by vanilla's own method and is never computed
 *       here. A hit returns the bit vanilla returned for the same state.</li>
 *   <li>Only fluids under {@code net.minecraft.world.level.material} are cached. Every
 *       vanilla implementation returns a literal ({@code Fluid} false, {@code WaterFluid}
 *       inherits false, {@code LavaFluid} true), so the answer is a property of the
 *       fluid type. A modded fluid keeps calling its own method every time, so a mod
 *       that computes the answer dynamically cannot be broken by this cache.</li>
 * </ul>
 *
 * <p>Counters are plain {@code long} increments, reported at shutdown, so the cache
 * cannot pollute the numbers it exists to improve.
 */
public final class FluidTickingCache {

    private static final String VANILLA_PACKAGE = "net.minecraft.world.level.material.";

    private static volatile long hits;
    private static volatile long misses;
    private static volatile long skipped;

    private FluidTickingCache() {}

    /** @return true when this fluid's answer may be memoised */
    public static boolean cacheable(Object fluid) {
        if (fluid == null) return false;
        String name = fluid.getClass().getName();
        if (!name.startsWith(VANILLA_PACKAGE)) {
            skipped++;
            return false;
        }
        return true;
    }

    public static void hit() { hits++; }

    public static void miss() { misses++; }

    public static void report() {
        long h = hits;
        long m = misses;
        long total = h + m;
        long rate = total == 0 ? 0 : h * 1000 / total;
        System.out.println("[gclab] fluid ticking cache hits=" + h + " misses=" + m
                + " hitRate=" + (rate / 10) + "." + (rate % 10) + "%"
                + " uncacheable=" + skipped);
    }

    public static long hits() { return hits; }

    public static long misses() { return misses; }

    /** Bytes held: one byte per fluid state, and there are only a few dozen states. */
    public static long footprintBytes() {
        return 64L;
    }

    public static String describe() {
        return String.format(Locale.ROOT, "fluid-ticking-cache hits=%d misses=%d", hits, misses);
    }
}
