package dev.gclab.mod;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * JFR-backed allocation profiler.
 *
 * <p>The phase counters say where in the tick the garbage is produced. They do
 * not say which class is being allocated, and guessing at that is how "optimized"
 * mods end up shaving a hot spot that was never hot. JFR's
 * {@code jdk.ObjectAllocationSample} answers it directly: every sample carries an
 * estimated weight in bytes, so summing weights per class gives the real ranking.
 *
 * <p>The recording is written to {@code gclab-alloc.jfr} and aggregated after the
 * server stops, so the profile itself costs the measured window nothing.
 */
public final class AllocProfile {

    private static final int TOP = Integer.getInteger("gclab.profile.top", 25);

    private static Object recording;
    private static Path file;

    private AllocProfile() {}

    public static void start() {
        if (!Boolean.getBoolean("gclab.profile")) return;
        try {
            file = Paths.get("gclab-alloc.jfr").toAbsolutePath();
            Files.deleteIfExists(file);

            Class<?> recClass = Class.forName("jdk.jfr.Recording");
            recording = recClass.getConstructor().newInstance();
            Object setting = recClass.getMethod("enable", String.class).invoke(recording, "jdk.ObjectAllocationSample");
            setting.getClass().getMethod("with", String.class, String.class)
                    .invoke(setting, "throttle", "500/s");
            recClass.getMethod("setToDisk", boolean.class).invoke(recording, true);
            recClass.getMethod("start").invoke(recording);
            System.out.println("[gclab] JFR allocation sampling started -> " + file);
        } catch (Throwable t) {
            recording = null;
            System.out.println("[gclab] JFR allocation sampling unavailable: " + t);
        }
    }

    public static void stopAndReport() {
        if (recording == null) return;
        try {
            Class<?> recClass = recording.getClass();
            recClass.getMethod("stop").invoke(recording);
            recClass.getMethod("dump", Path.class).invoke(recording, file);
            recClass.getMethod("close").invoke(recording);
        } catch (Throwable t) {
            System.out.println("[gclab] JFR dump failed: " + t);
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
        long[] total = new long[1];
        long[] samples = new long[1];

        try {
            Class<?> rfClass = Class.forName("jdk.jfr.consumer.RecordingFile");
            java.lang.reflect.Constructor rfCtor = rfClass.getConstructor(Path.class);
            Object rf = rfCtor.newInstance(file);
            var hasMore = rfClass.getMethod("hasMoreEvents");
            var readEvent = rfClass.getMethod("readEvent");
            var evClass = Class.forName("jdk.jfr.consumer.RecordedEvent");
            var getType = evClass.getMethod("getEventType");
            var typeClass = Class.forName("jdk.jfr.consumer.RecordedEventType");
            var getName = typeClass.getMethod("getName");
            var getLong = evClass.getMethod("getLong", String.class);
            var getValue = evClass.getMethod("getValue", String.class);
            var rcClass = Class.forName("jdk.jfr.consumer.RecordedClass");
            var rcName = rcClass.getMethod("getName");

            while ((Boolean) hasMore.invoke(rf)) {
                Object ev = readEvent.invoke(rf);
                String name = (String) getName.invoke(getType.invoke(ev));
                if (!"jdk.ObjectAllocationSample".equals(name)) continue;

                Object cls = getValue.invoke(ev, "objectClass");
                String clsName = cls == null ? "unknown" : (String) rcName.invoke(cls);
                long weight = (Long) getLong.invoke(ev, "weight");
                if (weight <= 0) continue;

                byClass.computeIfAbsent(clsName, k -> new long[2]);
                long[] slot = byClass.get(clsName);
                slot[0] += weight;
                slot[1]++;
                total[0] += weight;
                samples[0]++;
            }
            rfClass.getMethod("close").invoke(rf);
        } catch (Throwable t) {
            System.out.println("[gclab] JFR read failed: " + t);
            return;
        }

        if (total[0] == 0) {
            System.out.println("[gclab] allocation profile empty");
            return;
        }

        List<Map.Entry<String, long[]>> ranked = new ArrayList<>(byClass.entrySet());
        ranked.sort((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0]));

        System.out.printf(Locale.ROOT,
                "[gclab] alloc profile samples=%d estimated=%d B%n", samples[0], total[0]);
        int n = 0;
        for (Map.Entry<String, long[]> e : ranked) {
            if (++n > TOP) break;
            long bytes = e.getValue()[0];
            long share = bytes * 1000 / total[0];
            System.out.printf(Locale.ROOT,
                    "[gclab] alloc class #%d %s %d B %.1f%% samples=%d%n",
                    n, e.getKey(), bytes, share / 10.0, e.getValue()[1]);
        }
    }
}