package dev.gclab.core;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedStackTrace;
import jdk.jfr.consumer.RecordingFile;

/**
 * Where the CPU time actually goes, sampled.
 *
 * <p>Every "optimise the hot math" plan starts with somebody's guess about which
 * math is hot. This project already paid for that habit once: a native collision
 * kernel was built, made bit-exact, benchmarked 2x faster per call, and then the
 * census measured collision at 3.1% of the tick with 2.2 shapes per query -- a
 * ceiling low enough that the JNI boundary alone would eat the win. Guessing again
 * is not allowed, so the next target gets picked from samples.
 *
 * <p>{@code jdk.ExecutionSample} gives the running method plus its stack. Two
 * numbers come out of it and they answer different questions:
 * <ul>
 *   <li><b>self</b> -- the innermost frame. This is where the cycles are burned and
 *       the only thing a native kernel can actually remove.</li>
 *   <li><b>total</b> -- any frame in the stack. A method high in total but low in
 *       self is a caller: it is paying for its callees, not for itself.</li>
 * </ul>
 * Ranking by self is what keeps a plan honest, and printing both is what stops
 * "this method is hot" from being true only by inheritance.
 *
 * <p>Sampling only: one stack copy per 10 ms per thread, no instrumentation, no
 * per-call counter. A profiler that changes the thing it measures reports its own
 * overhead as a finding.
 */
public final class CpuProfile {

    private static final int TOP = Integer.getInteger("gclab.cpu.top", 25);
    private static final String PERIOD = System.getProperty("gclab.cpu.period", "10ms");

    private static final String[] FOREIGN = {
        "java.", "jdk.", "sun.", "javax.", "com.sun.",
        "org.spongepowered.", "net.neoforged.", "net.minecraftforge.",
        "com.google.", "it.unimi.", "org.objectweb.", "org.slf4j.",
        "com.mojang.", "org.apache.", "org.lwjgl.", "io.netty."
    };

    private static Recording recording;
    private static Path file;

    private CpuProfile() {}

    public static void start() {
        if (!Boolean.getBoolean("gclab.cpu")) return;
        try {
            file = Paths.get("gclab-cpu.jfr").toAbsolutePath();
            Files.deleteIfExists(file);
            recording = new Recording();
            recording.enable("jdk.ExecutionSample").with("period", PERIOD).withStackTrace();
            recording.setToDisk(true);
            recording.start();
            System.out.println("[gclab] JFR cpu sampling started -> " + file);
        } catch (Throwable t) {
            recording = null;
            System.out.println("[gclab] JFR cpu sampling unavailable: " + t);
        }
    }

    public static void stopAndReport() {
        if (recording == null) return;
        try {
            recording.stop();
            recording.dump(file);
            recording.close();
        } catch (Throwable t) {
            System.out.println("[gclab] JFR cpu dump failed: " + t);
            recording = null;
            return;
        }
        recording = null;
        report();
    }

    private static void report() {
        if (file == null || !Files.isRegularFile(file)) {
            System.out.println("[gclab] no cpu profile file");
            return;
        }
        Map<String, Long> self = new HashMap<>();
        Map<String, Long> total = new HashMap<>();
        Map<String, Long> path = new HashMap<>();
        long samples = 0;

        try {
            for (RecordedEvent ev : RecordingFile.readAllEvents(file)) {
                if (!"jdk.ExecutionSample".equals(ev.getEventType().getName())) continue;
                RecordedStackTrace trace = ev.getStackTrace();
                if (trace == null) continue;
                List<RecordedFrame> frames = trace.getFrames();
                if (frames.isEmpty()) continue;
                samples++;

                String inner = frameName(frames.get(0));
                bump(self, inner);

                java.util.LinkedHashSet<String> game = new java.util.LinkedHashSet<>();
                List<String> firstTwo = new ArrayList<>(2);
                for (RecordedFrame f : frames) {
                    String n = frameName(f);
                    if (!isGame(n)) continue;
                    if (firstTwo.size() < 2) firstTwo.add(n);
                    game.add(n);
                }
                if (!firstTwo.isEmpty()) {
                    bump(path, firstTwo.size() > 1 ? firstTwo.get(0) + " <- " + firstTwo.get(1) : firstTwo.get(0));
                }
                // A method counts once per sample, so a deep stack cannot inflate it.
                for (String n : game) bump(total, n);
            }
        } catch (Throwable t) {
            System.out.println("[gclab] JFR cpu read failed: " + t);
            return;
        }

        if (samples == 0) {
            System.out.println("[gclab] cpu profile empty");
            return;
        }

        System.out.printf(Locale.ROOT, "[gclab] cpu profile samples=%d period=%s%n", samples, PERIOD);
        printRanked("self", self, samples);
        printRanked("total", total, samples);
        printRanked("callpath", path, samples);
    }

    /** Full {@code pkg.Class.method}, short enough to read but unambiguous. */
    private static String frameName(RecordedFrame f) {
        try {
            String owner = f.getMethod().getType().getName();
            if (owner == null || owner.isBlank()) return "native or unknown";
            return owner + "." + f.getMethod().getName();
        } catch (Throwable t) {
            return "native or unknown";
        }
    }

    /**
     * Game frames are everything outside the JDK, the loader, libraries and the
     * profiler itself. Filtering on the full name is the only way to tell a
     * {@code java.util.HashMap.get} from a {@code HashMap.get} in game code.
     */
    private static boolean isGame(String full) {
        if (full == null) return false;
        for (String p : FOREIGN) {
            if (full.startsWith(p)) return false;
        }
        if (full.startsWith("dev.gclab.core.CpuProfile")) return false;
        return full.startsWith("net.minecraft.") || full.startsWith("dev.gclab.")
                || full.startsWith("com.mojang.");
    }

    private static void bump(Map<String, Long> map, String key) {
        map.merge(key, 1L, Long::sum);
    }

    private static void printRanked(String label, Map<String, Long> map, long samples) {
        List<Map.Entry<String, Long>> ranked = new ArrayList<>(map.entrySet());
        ranked.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
        int n = 0;
        for (Map.Entry<String, Long> e : ranked) {
            if (++n > TOP) break;
            System.out.printf(Locale.ROOT, "[gclab] cpu %s #%d %s samples=%d %.2f%%%n",
                    label, n, pretty(e.getKey()), e.getValue(), e.getValue() * 100.0 / samples);
        }
    }

    /** {@code a.b.C.m <- a.b.D.n} becomes {@code C.m <- D.n}: readable, still exact. */
    private static String pretty(String key) {
        String[] parts = key.split(" <- ", 2);
        StringBuilder sb = new StringBuilder(shortName(parts[0]));
        if (parts.length > 1) sb.append(" <- ").append(shortName(parts[1]));
        return sb.toString();
    }

    private static String shortName(String full) {
        int i = full.lastIndexOf('.');
        if (i < 0) return full;
        int j = full.lastIndexOf('.', i - 1);
        return j < 0 ? full : full.substring(j + 1);
    }
}
