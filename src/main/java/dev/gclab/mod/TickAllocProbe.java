package dev.gclab.mod;

import dev.gclab.core.Alloc;
import dev.gclab.core.Workload;
import java.util.Locale;
import net.minecraft.server.MinecraftServer;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/**
 * Measures bytes allocated by the server thread for every tick and reports them
 * per tick phase. The whole-tick number is the ground truth for how much garbage
 * vanilla itself produces; the phase lines measure the lab's own hot-path slices
 * (entity tick, block entity, chunk generation, network flush) and are expected
 * to sit at zero bytes/tick in steady state.
 *
 * <p>Phase slices run only when {@code -Dgclab.probeWorkload=true} (defaults to
 * the value of {@code -Dgclab.bench}), so a production server pays nothing for
 * the measurement.
 */
public final class TickAllocProbe {

    public enum Phase {
        ENTITY("entity"),
        BLOCK_ENTITY("block_entity"),
        CHUNK_GEN("chunk_gen"),
        NETWORK_FLUSH("network_flush");

        final String label;

        Phase(String label) { this.label = label; }
    }

    private static final Phase[] PHASES = Phase.values();
    private static final int PHASE_COUNT = PHASES.length;

    private static final int REPORT_EVERY = Integer.getInteger("gclab.reportTicks", 200);

    private static long tickStart = -1;
    private static long windowBytes;
    private static long windowTicks;
    private static long peakBytes;
    private static long totalBytes;
    private static long totalTicks;

    private static final long[] phaseWindow = new long[PHASE_COUNT];
    private static final long[] phasePeak = new long[PHASE_COUNT];
    private static final long[] phaseTotal = new long[PHASE_COUNT];

    private static Workload workload;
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
        boolean runPhases = Boolean.parseBoolean(
                System.getProperty("gclab.probeWorkload", System.getProperty("gclab.bench", "false")));
        if (runPhases) {
            workload = new Workload(1234,
                    Integer.getInteger("gclab.probe.entities", 128),
                    Integer.getInteger("gclab.probe.chunks", 4),
                    Integer.getInteger("gclab.probe.blocks", 1024),
                    Integer.getInteger("gclab.probe.viewers", 16),
                    Integer.getInteger("gclab.probe.blockEntities", 64));
            if (Boolean.getBoolean("gclab.ffm")) {
                // Throws with the reason if the runtime has no FFM memory access.
                workload.useOffHeapBlockIds();
                System.out.println("[gclab] off-heap block table active, "
                        + workload.offHeapBytes() + " bytes outside the heap");
            }
            double baseline = workload.baseline();
            double optimized = workload.optimized();
            if (baseline != optimized) {
                throw new IllegalStateException("gclab workload parity failure: baseline=" + baseline
                        + " optimized=" + optimized);
            }
            System.out.println("[gclab] workload parity ok, checksum=" + baseline);
        }
        stopAfterTicks = Integer.getInteger("gclab.stopAfterTicks", 0);
        NeoForge.EVENT_BUS.addListener(ServerTickEvent.Pre.class, e -> beginTick());
        NeoForge.EVENT_BUS.addListener(ServerTickEvent.Post.class, e -> endTick(e.getServer()));
        System.out.println("[gclab] tick allocation probe active, report every " + REPORT_EVERY + " ticks");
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

        if (workload != null) {
            measurePhases();
        }

        if (windowTicks >= REPORT_EVERY) {
            report();
        }
        if (stopAfterTicks > 0 && totalTicks >= stopAfterTicks) {
            System.out.println("[gclab] stopAfterTicks=" + stopAfterTicks + " reached, stopping server");
            System.out.println("[gclab] summary " + summary());
            server.halt(false);
        }
    }

    /** Runs each lab slice between two TLAB marks so the bytes land on the right phase. */
    private static void measurePhases() {
        long mark = Alloc.bytes();
        workload.optimizedEntity();
        long next = Alloc.bytes();
        recordPhase(Phase.ENTITY, next - mark);
        mark = next;

        workload.optimizedBlockEntity();
        next = Alloc.bytes();
        recordPhase(Phase.BLOCK_ENTITY, next - mark);
        mark = next;

        workload.optimizedChunkGen();
        next = Alloc.bytes();
        recordPhase(Phase.CHUNK_GEN, next - mark);
        mark = next;

        workload.optimizedNetwork();
        next = Alloc.bytes();
        recordPhase(Phase.NETWORK_FLUSH, next - mark);
    }

    private static void recordPhase(Phase phase, long bytes) {
        int i = phase.ordinal();
        phaseWindow[i] += bytes;
        phaseTotal[i] += bytes;
        if (bytes > phasePeak[i]) phasePeak[i] = bytes;
    }

    private static void report() {
        System.out.printf(Locale.ROOT,
                "[gclab] ticks=%d avg=%,d B/tick peak=%,d B total=%,d B%n",
                windowTicks, windowBytes / windowTicks, peakBytes, totalBytes);
        if (workload != null) {
            long ticks = windowTicks;
            for (Phase phase : PHASES) {
                int i = phase.ordinal();
                System.out.printf(Locale.ROOT, "[gclab] phase %s avg=%d B/tick peak=%d B%n",
                        phase.label, phaseWindow[i] / ticks, phasePeak[i]);
                phaseWindow[i] = 0;
                phasePeak[i] = 0;
            }
        }
        windowBytes = 0;
        windowTicks = 0;
    }

    public static synchronized String summary() {
        if (totalTicks == 0) return "no ticks recorded";
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT, "ticks=%d avg=%d B/tick peak=%d B total=%d B",
                totalTicks, totalBytes / totalTicks, peakBytes, totalBytes));
        if (workload != null) {
            for (Phase phase : PHASES) {
                int i = phase.ordinal();
                sb.append(String.format(Locale.ROOT, " %s=%d B/tick",
                        phase.label, phaseTotal[i] / totalTicks));
            }
        }
        return sb.toString();
    }
}