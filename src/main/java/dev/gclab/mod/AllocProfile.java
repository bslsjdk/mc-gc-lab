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
 * <p>Each sample also carries a stack trace, so the same pass reports three
 * useful views: the allocated class, the allocation site (first frame in game
 * code that is not a constructor), and the caller of that site. "AABB" is not
 * actionable, "AABB from AABB.inflate called by Entity.checkInsideBlocks" is a
 * specific method with a specific caller, which is what an optimization has to
 * target.
 *
 * <p>Sampling starts after the warmup window, at the same boundary the phase
 * accounting starts, so the class ranking and the phase numbers describe the
 * same steady state.
 */
public final class AllocProfile {

    private static final int TOP = Integer.getInteger("gclab.profile.top", 25);

    /** Prefixes that mean "not the game", skipped when walking the stack. */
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
        Map<String, long[]> byCallPath = new HashMap<>();
        long total = 0;
        long samples = 0;

        try {
            for (RecordedEvent ev : RecordingFile.readAllEvents(file)) {
                if (!"jdk.ObjectAllocationSample".equals(ev.getEventType().getName())) continue;
                RecordedClass cls = ev.getValue("objectClass");
                String name = cls == null ? "unknown" : cls.getName();
                long weight = ev.getLong("weight");
                if (weight <= 0) continue;

                bump(byClass, name, weight);

                String[] frames = gameFrames(ev.getStackTrace());
                String site = frames.length > 0 ? frames[0] : "outside game code";
                String caller = frames.length > 1 ? frames[1] : "-";

                bump(bySite, site, weight);
                bump(byClassSite, name + " @ " + site, weight);
                // The two-frame path is the actionable one: it names the method
                // that allocates and the method that made it do so.
                bump(byCallPath, site + " <- " + caller, weight);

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
        printRanked("callpath", byCallPath, samples);
    }

    private static void bump(Map<String, long[]> map, String key, long weight) {
        long[] slot = map.computeIfAbsent(key, k -> new long[2]);
        slot[0] += weight;
        slot[1]++;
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
     * Game-code frames of a stack trace, innermost first, with constructors
     * removed: "this object was created" is not the reason it was created.
     */
    private static String[] gameFrames(RecordedStackTrace trace) {
        if (trace == null) return new String[0];
        List<String> out = new ArrayList<>(4);
        for (RecordedFrame f : trace.getFrames()) {
            String owner = f.getMethod().getType().getName();
            if (isForeign(owner)) continue;
            if (!(owner.startsWith("net.minecraft.") || owner.startsWith("dev.gclab."))) continue;
            String method = f.getMethod().getName();
            if ("<init>".equals(method) || "<clinit>".equals(method)) continue;
            out.add(shortName(owner) + "." + method);
            if (out.size() == 2) break;
        }
        return out.toArray(new String[0]);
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