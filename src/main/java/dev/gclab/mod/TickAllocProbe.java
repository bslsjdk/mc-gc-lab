package dev.gclab.mod;

import dev.gclab.core.Alloc;
import dev.gclab.core.Phases;
import java.util.Locale;
import net.minecraft.server.MinecraftServer;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/**
 * Per-tick allocation probe.
 *
 * <p>The whole-tick number is what vanilla actually hands to the GC. The phase
 * lines come from the mixins in {@code dev.gclab.mixin}, which measure real
 * {@code Entity#tick}, {@code ServerLevel#tickChunk} and
 * {@code ServerChunkCache#tick}. There is no synthetic workload here.
 *
 * <p>Whatever the hooks do not cover is reported as an explicit remainder, so a
 * large unattributed slice is visible instead of being hidden by a tidy list of
 * zeros.
 */
public final class TickAllocProbe {

    private static final int REPORT_EVERY = Integer.getInteger("gclab.reportTicks", 200);

    private static long tickStart = -1;
    private static long windowBytes;
    private static long windowTicks;
    private static long peakBytes;
    private static long totalBytes;
    private static long totalTicks;
    private static int stopAfterTicks;
    private static boolean installed;

    private TickAllocProbe() {}

    public static synchronized void install() {
        if (installed) return;
        installed = true;
        if (!Alloc.supported()) {
            System.out.println("[gclab] thread allocation counters unavailable; probe idle");
            return;
        }

        stopAfterTicks = Integer.getInteger("gclab.stopAfterTicks", 0);
        Phases.setActive(true);

        NeoForge.EVENT_BUS.addListener(ServerTickEvent.Pre.class, e -> beginTick());
        NeoForge.EVENT_BUS.addListener(ServerTickEvent.Post.class, e -> endTick(e.getServer()));

        int attached = Phases.attachedCount();
        System.out.println("[gclab] tick allocation probe active, report every " + REPORT_EVERY + " ticks");
        System.out.println("[gclab] phase hooks attached: " + attached + "/" + Phases.COUNT);
        if (attached == 0) {
            System.out.println("[gclab] WARNING no phase hook attached, only the whole-tick number is real");
        }
    }

    private static void beginTick() {
        tickStart = Alloc.bytes();
    }

    private static void endTick(MinecraftServer server) {
        if (tickStart < 0) return;
        long now = Alloc.bytes();
        long tickBytes = now - tickStart;
        tickStart = -1;

        windowBytes += tickBytes;
        windowTicks++;
        totalBytes += tickBytes;
        totalTicks++;
        if (tickBytes > peakBytes) peakBytes = tickBytes;

        if (windowTicks >= REPORT_EVERY) {
            report();
        }
        if (stopAfterTicks > 0 && totalTicks >= stopAfterTicks) {
            System.out.println("[gclab] stopAfterTicks=" + stopAfterTicks + " reached, stopping server");
            System.out.println("[gclab] summary " + summary());
            server.halt(false);
        }
    }

    private static void report() {
        long window = windowBytes;
        long ticks = windowTicks;
        System.out.printf(Locale.ROOT,
                "[gclab] ticks=%d avg=%,d B/tick peak=%,d B total=%,d B%n",
                ticks, window / ticks, peakBytes, totalBytes);
        long attributed = Phases.printWindow(ticks, window);
        long rest = window - attributed;
        long restAvg = rest / ticks;
        long restShare = window == 0 ? 0 : (rest * 100) / window;
        System.out.printf(Locale.ROOT,
                "[gclab] phase unattributed avg=%d B/tick share=%d%% (server loop, players, saves)%n",
                restAvg, restShare);
        windowBytes = 0;
        windowTicks = 0;
    }

    public static synchronized String summary() {
        if (totalTicks == 0) return "no ticks recorded";
        return String.format(Locale.ROOT, "ticks=%d avg=%d B/tick peak=%d B total=%d B %s",
                totalTicks, totalBytes / totalTicks, peakBytes, totalBytes,
                Phases.summaryLine(totalTicks));
    }
}