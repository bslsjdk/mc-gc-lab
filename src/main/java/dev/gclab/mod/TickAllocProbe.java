package dev.gclab.mod;

import dev.gclab.core.Alloc;
import java.util.Locale;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.common.NeoForge;

/**
 * Measures bytes allocated by the server thread for every tick and prints a
 * rolling summary. This is the number that drives GC pause frequency, so it is
 * the number an optimization has to move.
 */
public final class TickAllocProbe {
    private static final int REPORT_EVERY = Integer.getInteger("gclab.reportTicks", 200);

    private static long tickStart = -1;
    private static long tickBytes;
    private static long windowBytes;
    private static long windowTicks;
    private static long peakBytes;
    private static long totalBytes;
    private static long totalTicks;
    private static boolean installed;

    private TickAllocProbe() {}

    public static synchronized void install() {
        if (installed) return;
        installed = true;
        if (!Alloc.supported()) {
            System.out.println("[gclab] thread allocation counters unavailable; probe idle");
            return;
        }
        NeoForge.EVENT_BUS.addListener(ServerTickEvent.Pre.class, e -> tickStart = Alloc.bytes());
        NeoForge.EVENT_BUS.addListener(ServerTickEvent.Post.class, e -> record());
        System.out.println("[gclab] tick allocation probe active, report every " + REPORT_EVERY + " ticks");
    }

    private static void record() {
        if (tickStart < 0) return;
        tickBytes = Alloc.bytes() - tickStart;
        tickStart = -1;

        windowBytes += tickBytes;
        windowTicks++;
        totalBytes += tickBytes;
        totalTicks++;
        if (tickBytes > peakBytes) peakBytes = tickBytes;

        if (windowTicks >= REPORT_EVERY) {
            System.out.printf(Locale.ROOT,
                    "[gclab] ticks=%d avg=%,d B/tick peak=%,d B total=%,d B%n",
                    windowTicks, windowBytes / windowTicks, peakBytes, totalBytes);
            windowBytes = 0;
            windowTicks = 0;
        }
    }

    public static synchronized String summary() {
        if (totalTicks == 0) return "no ticks recorded";
        return String.format(Locale.ROOT, "ticks=%d avg=%d B/tick peak=%d B total=%d B",
                totalTicks, totalBytes / totalTicks, peakBytes, totalBytes);
    }
}
