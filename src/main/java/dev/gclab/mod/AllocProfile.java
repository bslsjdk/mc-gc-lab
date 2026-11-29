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
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedStackTrace;
import jdk.jfr.consumer.RecordingFile;

/**
 * JFR-backed allocation profiler.
 *
 * <p>The phase counters say where in the tick the garbage is produced. They do
 * not say which class is being allocated or which line of game code asked for
 * it, and guessing at that is how "optimized" mods end up shaving a hot spot
 * that was never hot.
 *
 * <p>Ranking is by sample count, never by estimated weight. JFR extrapolates a
 * weight per sample and one unlucky sample can claim tens of gigabytes, which
 * put class loading at 81% of the total and hid every real hot spot. Sample
 * count is the part that cannot be inflated, so it drives the order and the
 * weight is printed next to it for context only.
 *
 * <p>Each sample also carries a stack trace, so the same pass reports the
 * allocation site: the first frame that is not a constructor, restricted to
 * game code. "AABB" alone is not actionable; "AABB from Entity.getBoundingBox"
 * is a specific method to look at.
 *
 * <p>Sampling starts after the load exists and stops right before the server
 * halts, so the profile describes the steady state and not world generation.
 */
public final class AllocProfile {

    private static final int TOP = Integer.getInteger("gclab.profile.top", 25);

    /** Prefixes that mean "not the game", skipped when looking for the site. */
    private static final String[] FOREIGN = {
        "java.", "jdk.", "sun.", "javax.", "com.sun.",
        "org.spongepowered.", "net.neoforged.", "net.minecraftforge.",
        "com.google.", "it.unimi.", "org.objectweb.", "org.slf4j.",
        "com.mojang.", "org.apache."
    };

    private static Recording recording;
    private static Path file;

    private AllocProfile() {}

    public static void start() {
        if (!Boolean.getBoolean("gclab.profile")) return;
        try {
            file = Paths.get("gclab-alloc.jfr").toAbsolutePath();
            Files.deleteIfExists(file);

            recording = new Recording();
            recording.enable("jdk.ObjectAllocationSample")
                    .with("throttle", "500/s")
                    .withStackTrace();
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
        Map<String, long[]> bySite = new HashMap<>();
        Map<String, long[]> byClassSite = new HashMap<>();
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

                String site = siteOf(ev.getStackTrace());
                long[] s = bySite.computeIfAbsent(site, k -> new long[2]);
                s[0] += weight;
                s[1]++;

                String pair = name + " @ " + site;
                long[] p = byClassSite.computeIfAbsent(pair, k -> new long[2]);
                p[0] += weight;
                p[1]++;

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

        System.out.printf(Locale.ROOT,
                "[gclab] alloc profile samples=%d estimated=%d B ranked by sample count%n",
                samples, total);

        printRanked("class", byClass, samples);
        printRanked("site", bySite, samples);
        printRanked("class site", byClassSite, samples);
    }

    private static void printRanked(String label, Map<String, long[]> map, long samples) {
        List<Map.Entry<String, long[]>> ranked = new ArrayList<>(map.entrySet());
        ranked.sort((a, b) -> Long.compare(b.getValue()[1], a.getValue()[1]));
        int n = 0;
        for (Map.Entry<String, long[]> e : ranked) {
            if (++n > TOP) break;
            long count = e.getValue()[1];
            long bytes = e.getValue()[0];
            long share = count * 1000 / samples;
            System.out.printf(Locale.ROOT,
                    "[gclab] alloc %s #%d %s samples=%d %.1f%% est=%d B%n",
                    label, n, e.getKey(), count, share / 10.0, bytes);
        }
    }

    /**
     * The allocation site: the first frame in game code that is not a
     * constructor of the allocated class itself. Constructors only say "this
     * object was created", the caller says why.
     */
    private static String siteOf(RecordedStackTrace trace) {
        if (trace == null) return "no stack";
        List<RecordedFrame> frames = trace.getFrames();
        for (RecordedFrame f : frames) {
            String owner = f.getMethod().getType().getName();
            if (isForeign(owner)) continue;
            if (!(owner.startsWith("net.minecraft.") || owner.startsWith("dev.gclab."))) continue;
            String method = f.getMethod().getName();
            if ("<init>".equals(method) || "<clinit>".equals(method)) continue;
            return shortName(owner) + "." + method;
        }
        return "outside game code";
    }

    private static boolean isForeign(String owner) {
        for (String p : FOREIGN) {
            if (owner.startsWith(p)) return true;
        }
        return false;
    }

    private static String shortName(String owner) {
        String s = owner;
        int i = s.lastIndexOf('.');
        if (i >= 0) s = s.substring(i + 1);
        return s;
    }
}