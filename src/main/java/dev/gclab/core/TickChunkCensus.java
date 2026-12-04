package dev.gclab.core;

import java.util.Locale;

/**
 * How much of the tick is random-tick bookkeeping, and what does one fluid query cost?
 *
 * <p>The CPU profile put {@code FluidState.isRandomlyTicking} at 14.6% of self samples
 * and the whole {@code ServerLevel.tickChunk} at 22.3% of total samples. Those two
 * numbers cannot both be read literally: the method body is one field read and one
 * virtual call, so either it is being called an enormous number of times or the
 * sampler is attributing inlined callee work to its frame. Deciding which without
 * counting is how a project spends a week "optimising" a two-instruction method.
 *
 * <p>So this counts the calls. Per chunk tick it records the number of sections
 * scanned, how many of them are randomly ticking, and how many {@code FluidState.isRandomlyTicking} queries happened with how many
 * true answers. Dividing the wall time inside {@code tickChunk} by the fluid query
 * count gives nanoseconds per query, which is the only number that can say whether
 * there is anything to win.
 *
 * <p>Observation only: counters are plain {@code long} increments, no allocation, no
 * cancellation, no behaviour change.
 */
public final class TickChunkCensus {

    private static final boolean ON = Boolean.getBoolean("gclab.tickcensus");

    private static long chunkCalls;
    private static long chunkNanos;
    private static long sections;
    private static long sectionsTicking;
    private static long fluidQueries;
    private static long fluidAnswered;
    private static long fluidTicking;

    private static int depth;
    private static long enteredAt;

    private TickChunkCensus() {}

    public static boolean enabled() { return ON; }

    public static void enterChunk() {
        if (!ON) return;
        if (depth++ != 0) return;
        enteredAt = System.nanoTime();
        chunkCalls++;
    }

    public static void exitChunk() {
        if (!ON) return;
        if (--depth != 0) return;
        chunkNanos += System.nanoTime() - enteredAt;
    }

    public static void section(boolean ticking) {
        if (!ON) return;
        sections++;
        if (ticking) sectionsTicking++;
    }

    /** One call, counted before the body runs, so a memo cannot hide it. */
    public static void fluidQuery() {
        if (!ON) return;
        fluidQueries++;
    }

    /** One call that actually reached vanilla, and what it answered. */
    public static void fluidAnswered(boolean ticking) {
        if (!ON) return;
        fluidAnswered++;
        if (ticking) fluidTicking++;
    }

    public static void report() {
        if (!ON) {
            System.out.println("[gclab] tickchunk census off");
            return;
        }
        long tick = TickTimes.totalNanos();
        double nsPerFluid = fluidQueries == 0 ? 0.0 : (double) chunkNanos / fluidQueries;
        System.out.printf(Locale.ROOT,
                "[gclab] tickchunk census chunks=%d sections=%d sections_ticking=%d "
                        + "fluid_queries=%d fluid_answered=%d fluid_ticking=%d "
                        + "time_ms=%.1f tick_ms=%.1f share=%.2f%% ns_per_fluid_query=%.1f%n",
                chunkCalls, sections, sectionsTicking,
                fluidQueries, fluidAnswered, fluidTicking,
                chunkNanos / 1_000_000.0, tick / 1_000_000.0,
                tick == 0 ? 0.0 : chunkNanos * 100.0 / tick, nsPerFluid);
    }
}
