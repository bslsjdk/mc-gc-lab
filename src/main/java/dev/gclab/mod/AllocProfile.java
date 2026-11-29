package dev.gclab.mod;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedClass;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

/**
 * JFR-backed allocation profiler.
 *
 * <p>The phase counters say where in the tick the garbage is produced. They do
 * not say which class is being allocated, and guessing at that is how "optimized"
 * mods end up shaving a hot spot that was never hot. JFR's
 * {@code jdk.ObjectAllocationSample} answers it directly.
 *
 * <p>Ranking is by sample count, not by estimated weight. JFR extrapolates a
 * weight per sample and a single unlucky sample can claim tens of gigabytes,
 * which would put class loading at 81% and hide the real hot spots. Sample count
 * is the part that cannot be inflated, so it drives the order and the weight is
 * printed alongside for context.
 *
 * <p>Sampling starts after the load exists and stops right before the server
 * halts, so the profile describes the steady state.
 */
public final class AllocProfile {

    private static final int TOP = Integer.getInteger("gclab.profile.top", 25);

    private static Recording recording;
    private static Path file;

    private AllocProfile() {}

    public static void start() {
        if (!Boolean.getBoolean("gclab.profile")) return;
        try {
            file = Paths.get("gclab-alloc.jfr").toAbsolutePath();
            Files.deleteIfExists(file);

            recording = new Recording();
            recording.enable("jdk.ObjectAllocationSample").with("throttle", "500/s");
            recording.setToDisk(true);
            recording.start();
            System.out.println("[gclab] JFR allocation sampling started -> " + file);
        } catch (Throwable t) {
            recording = null;
            System.out.println("[gclab] JFR allocation sampling unavailable: " + t);
        }
    }

    public static void stopAndReport() {
        if (recording == null) return;
        try {
            recording.stop();
            recording.dump(file);
            recording.close();
        } catch (Throwable t) {
            System.out.println("[gclab] JFR dump failed: " + t);
            recording = null;
            return;
        }
        recording = null;
        report();
    }

    private static void report() {
        if (file == null || !Files.isRegularFile(file)) {
            System.out.println("[gclab] no allocation profile file");
            return;
        }

        Map<String, long[]> byClass = new HashMap<>();
        long total = 0;
        long samples = 0;

        try {
            for (RecordedEvent ev : RecordingFile.readAllEvents(file)) {
                if (!"jdk.ObjectAllocationSample".equals(ev.getEventType().getName())) continue;
                RecordedClass cls = ev.getValue("objectClass");
                String name = cls == null ? "unknown" : cls.getName();
                long weight = ev.getLong("weight");
                if (weight <= 0) continue;
                long[] slot = byClass.computeIfAbsent(name, k -> new long[2]);
                slot[0] += weight;
                slot[1]++;
                total += weight;
                samples++;
            }
        } catch (Throwable t) {
            System.out.println("[gclab] JFR read failed: " + t);
            return;
        }

        if (samples == 0) {
            System.out.println("[gclab] allocation profile empty");
            return;
        }

        List<Map.Entry<String, long[]>> ranked = new ArrayList<>(byClass.entrySet());
        ranked.sort((a, b) -> Long.compare(b.getValue()[1], a.getValue()[1]));

        System.out.printf(Locale.ROOT,
                "[gclab] alloc profile samples=%d estimated=%d B ranked by sample count%n",
                samples, total);
        int n = 0;
        for (Map.Entry<String, long[]> e : ranked) {
            if (++n > TOP) break;
            long count = e.getValue()[1];
            long bytes = e.getValue()[0];
            long share = count * 1000 / samples;
            System.out.printf(Locale.ROOT,
                    "[gclab] alloc class #%d %s samples=%d %.1f%% est=%d B%n",
                    n, e.getKey(), count, share / 10.0, bytes);
        }
    }
}