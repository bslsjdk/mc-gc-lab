package dev.gclab.mod;

import dev.gclab.core.Alloc;
import dev.gclab.core.Counters;
import dev.gclab.core.Opt;
import dev.gclab.core.Phases;
import dev.gclab.core.AabbInflateCache;
import dev.gclab.core.BitStorageParity;
import dev.gclab.core.AabbExpandCache;
import dev.gclab.core.CoordsCache;
import dev.gclab.core.CollideCensus;
import dev.gclab.core.CpuProfile;
import dev.gclab.core.FluidTickingCache;
import dev.gclab.core.ShapeCreateCache;
import dev.gclab.core.ShapeMoveCache;
import dev.gclab.core.WorldFingerprint;
import dev.gclab.core.TickChunkCensus;
import dev.gclab.core.TickTimes;
import java.util.Locale;
import net.minecraft.server.MinecraftServer;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/**
 * Per-tick allocation probe.
 *
 * <p>The whole-tick number is what vanilla actually hands to the GC. The phase
 * lines come from the mixins in {@code dev.gclab.mixin}, which measure real
 * {@code ServerLevel#tickNonPassenger}, {@code ServerLevel#tickChunk},
 * {@code ServerChunkCache#tick} and {@code ServerLevel#tick}. There is no
 * synthetic workload here.
 *
 * <p>Whatever the hooks do not cover is reported as an explicit remainder, and the
 * level tick is printed as its own bracket, so the remainder splits into "inside
 * the level tick but not in a hooked phase" and "outside the level tick entirely"
 * (network, saves, server bookkeeping). The remainder is clamped at zero: the
 * phases are measured with separate counter reads, so they can add up to a hair
 * more than the tick window, and printing a negative remainder would look like a
 * finding instead of measurement noise.
 *
 * <p>Bytes per tick is not the number a player feels, so the probe also records the
 * wall time of every measured tick and every GC pause that lands inside it. A run
 * that allocates 26% less and pauses for a shorter p99 is a real improvement; a run
 * that allocates less and still stutters is not, and the report says which happened.
 *
 * <p>A warmup window is skipped before accounting starts. Chunk generation,
 * lighting and the first passes over freshly summoned mobs are one-off costs; if
 * they land inside the measured window, the average of a short run is dominated by
 * them and two runs with identical settings still differ by tens of percent. The
 * allocation profile is started at the same boundary, for the same reason.
 *
 * <p>The run always terminates. The tick budget ends it from the tick thread, and a
 * watchdog thread ends it on wall clock even when the server has paused itself and
 * stopped ticking entirely — that failure mode previously turned the whole
 * measurement into a shell timeout instead of a result.
 */
public final class TickAllocProbe {

    private static final int REPORT_EVERY = Integer.getInteger("gclab.reportTicks", 200);

    private static long tickStart = -1;
    private static long tickStartNanos = -1;
    private static long windowBytes;
    private static long windowTicks;
    private static long peakBytes;
    private static long peakHeapBytes;
    private static long maxHeapBytes;
    private static long totalBytes;
    private static long totalTicks;
    private static int stopAfterTicks;
    private static int warmupTicks;
    private static long maxWallMillis;
    private static long startedAt;
    private static boolean installed;
    private static boolean stopping;
    private static boolean warm;
    private static MinecraftServer server;

    private TickAllocProbe() {}

    public static synchronized void install(MinecraftServer theServer) {
        if (installed) return;
        installed = true;
        server = theServer;
        if (!Alloc.supported()) {
            System.out.println("[gclab] thread allocation counters unavailable; probe idle");
            return;
        }

        stopAfterTicks = Integer.getInteger("gclab.stopAfterTicks", 0);
        warmupTicks = Integer.getInteger("gclab.warmupTicks", 400);
        maxWallMillis = Integer.getInteger("gclab.maxWall", 0) * 1000L;
        startedAt = System.currentTimeMillis();
        warm = warmupTicks <= 0;
        maxHeapBytes = Runtime.getRuntime().maxMemory();
        Phases.setActive(true);
        TickTimes.install();
        Opt.report();

        NeoForge.EVENT_BUS.addListener(ServerTickEvent.Pre.class, e -> beginTick());
        NeoForge.EVENT_BUS.addListener(ServerTickEvent.Post.class, e -> endTick());

        int attached = Phases.attachedCount();
        System.out.println("[gclab] tick allocation probe active, report every " + REPORT_EVERY + " ticks");
        System.out.println("[gclab] phase hooks attached: " + attached + "/" + Phases.COUNT);
        System.out.println("[gclab] warmup ticks skipped: " + warmupTicks);
        if (attached == 0) {
            System.out.println("[gclab] WARNING no phase hook attached, only the whole-tick number is real");
        }
        startWatchdog();
    }

    /**
     * Wall clock guard. A paused server stops ticking, so the tick budget can never
     * fire; without this the job would sit until the shell timeout and the
     * measurement would be reported as a failure even though the data was good.
     */
    private static void startWatchdog() {
        if (maxWallMillis <= 0) return;
        Thread t = new Thread(() -> {
            long deadline = startedAt + maxWallMillis;
            while (System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    return;
                }
            }
            stop("wall clock budget " + (maxWallMillis / 1000) + "s");
        }, "gclab-watchdog");
        t.setDaemon(true);
        t.start();
    }

    private static synchronized void stop(String why) {
        if (stopping) return;
        stopping = true;
        if (windowTicks > 0) report();
        System.out.println("[gclab] stopping server: " + why + " after " + totalTicks + " ticks");
        System.out.println("[gclab] summary " + summary());
        // Printed before the caches report so the fingerprint describes the world,
        // not the instrumentation. Only when asked: it is O(entities) strings.
        if (Boolean.getBoolean("gclab.fingerprint")) {
            WorldFingerprint.dump(server.getAllLevels());
        }
        ShapeMoveCache.report();
        ShapeCreateCache.report();
        AabbInflateCache.report();
        CoordsCache.report();
        AabbExpandCache.report();
        FluidTickingCache.report();
        BitStorageParity.report();
        long foot = ShapeMoveCache.footprintBytes() + ShapeCreateCache.footprintBytes()
                + AabbInflateCache.footprintBytes() + CoordsCache.footprintBytes()
                + AabbExpandCache.footprintBytes();
        System.out.println("[gclab] cache footprint per thread=" + (foot / 1024) + " KB"
                + " threads=" + Thread.getAllStackTraces().size()
                + " total_upper_bound=" + (foot * Thread.getAllStackTraces().size() / (1024 * 1024)) + " MB"
                + " (per-thread tables, allocated lazily)");
        System.out.printf(Locale.ROOT,
                "[gclab] heap peak_used=%d MB max=%d MB (%.0f%% of max)%n",
                peakHeapBytes / (1024 * 1024), maxHeapBytes / (1024 * 1024),
                maxHeapBytes == 0 ? 0.0 : peakHeapBytes * 100.0 / maxHeapBytes);
        CollideCensus.report();
        TickChunkCensus.report();
        Counters.report();
        AllocProfile.stopAndReport();
        CpuProfile.stopAndReport();
        System.out.println("[gclab] stopped");
        server.halt(false);
    }

    private static void beginTick() {
        tickStart = Alloc.bytes();
        tickStartNanos = System.nanoTime();
    }

    private static void endTick() {
        if (tickStart < 0) return;
        long now = Alloc.bytes();
        long tickBytes = now - tickStart;
        long tickNanos = System.nanoTime() - tickStartNanos;
        tickStart = -1;
        tickStartNanos = -1;

        if (!warm) {
            if (--warmupTicks <= 0) {
                warm = true;
                // Start the profile at the same boundary the accounting starts, so
                // class ranking and phase numbers describe the same window.
                TickTimes.reset();
                AllocProfile.start();
                CpuProfile.start();
                System.out.println("[gclab] warmup finished, measuring starts now");
            }
            return;
        }

        windowBytes += tickBytes;
        windowTicks++;
        totalBytes += tickBytes;
        totalTicks++;
        if (tickBytes > peakBytes) peakBytes = tickBytes;
        long used = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
        if (used > peakHeapBytes) peakHeapBytes = used;
        TickTimes.record(tickNanos);

        if (windowTicks >= REPORT_EVERY) {
            report();
        }
        if (stopAfterTicks > 0 && totalTicks >= stopAfterTicks) {
            stop("tick budget " + stopAfterTicks + " ticks");
        }
    }

    private static void report() {
        long window = windowBytes;
        long ticks = windowTicks;
        long avg = window / ticks;
        System.out.printf(Locale.ROOT,
                "[gclab] ticks=%d avg=%,d B/tick peak=%,d B total=%,d B%n",
                ticks, avg, peakBytes, totalBytes);

        long attributed = Phases.printWindow(ticks, window);
        long rest = Math.max(0, window - attributed);
        System.out.printf(Locale.ROOT,
                "[gclab] phase unattributed avg=%d B/tick share=%d%% (outside the hooked phases)%n",
                rest / ticks, window == 0 ? 0 : (rest * 100) / window);

        long level = Phases.lastWindowLevel();
        long outside = Math.max(0, avg - level);
        System.out.printf(Locale.ROOT,
                "[gclab] split level_tick avg=%d B/tick outside_level avg=%d B/tick share=%d%% "
                        + "(network, saves, server bookkeeping)%n",
                level, outside, avg == 0 ? 0 : (outside * 100) / avg);

        TickTimes.reportWindow();

        windowBytes = 0;
        windowTicks = 0;
    }

    public static synchronized String summary() {
        if (totalTicks == 0) return "no ticks recorded";
        return String.format(Locale.ROOT, "ticks=%d avg=%d B/tick peak=%d B total=%d B %s %s",
                totalTicks, totalBytes / totalTicks, peakBytes, totalBytes,
                Phases.summaryLine(totalTicks), TickTimes.summaryLine());
    }
}