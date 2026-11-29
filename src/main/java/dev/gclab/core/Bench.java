package dev.gclab.core;

import java.util.Locale;

/**
 * Runs both implementations, warms them up, then reports bytes allocated per
 * iteration and nanosecond timing, broken down by tick phase. Exits non-zero
 * when the optimized path allocates more than the configured budget.
 *
 * <p>{@code -Dgclab.ffm=true} routes the block-id table through the off-heap FFM
 * bridge. If the runtime cannot provide it the benchmark fails loudly with a
 * reason; there is no silent on-heap fallback.
 */
public final class Bench {

    private static final String[] PHASES = {"entity", "block_entity", "chunk_gen", "network_flush"};

    public static void main(String[] args) {
        int warmup = Integer.getInteger("gclab.warmup", 200);
        int iters = Integer.getInteger("gclab.iters", 400);
        long budget = Long.getLong("gclab.budgetBytes", 0L);
        boolean ffm = Boolean.getBoolean("gclab.ffm");

        System.out.println("alloc_supported=" + Alloc.supported());
        System.out.println("warmup=" + warmup + " iters=" + iters);

        Workload w = new Workload(42);
        if (ffm) {
            if (!OffHeapBlockIds.supported()) {
                System.out.println("ffm=on");
                System.out.println("BENCH_RESULT=FAIL");
                System.err.println("gclab.ffm=true but java.lang.foreign memory access is unavailable "
                        + "on this runtime; refusing to fall back to a heap array");
                System.exit(1);
            }
            w.useOffHeapBlockIds();
        }
        try {
            for (int i = 0; i < warmup; i++) {
                w.baseline();
                w.optimized();
            }

            Result base = measure(w, true, iters);
            Result opt = measure(w, false, iters);

            double ratio = base.totalBytes == 0 ? 0 : (double) opt.totalBytes / base.totalBytes;
            double speedup = opt.nsPerIter == 0 ? 0 : (double) base.nsPerIter / opt.nsPerIter;

            System.out.printf(Locale.ROOT, "baseline  bytes/iter=%,d  ns/iter=%,.0f%n",
                    base.perIter(), base.nsPerIter);
            System.out.printf(Locale.ROOT, "optimized bytes/iter=%,d  ns/iter=%,.0f%n",
                    opt.perIter(), opt.nsPerIter);
            System.out.println("baseline_by_phase  " + line(base));
            System.out.println("optimized_by_phase " + line(opt));
            System.out.println("ffm=" + (ffm ? "on" : "off")
                    + (ffm ? " offheap_block_bytes=" + w.offHeapBytes() : ""));
            System.out.printf(Locale.ROOT, "alloc_ratio=%.4f  speedup=%.3fx%n", ratio, speedup);
            System.out.printf(Locale.ROOT, "checksums_equal=%s%n", base.checksum == opt.checksum);

            boolean ok = base.checksum == opt.checksum && opt.totalBytes <= budget * iters;
            System.out.println(ok ? "BENCH_RESULT=PASS" : "BENCH_RESULT=FAIL");
            if (!ok) {
                System.err.println("optimized path allocated " + opt.totalBytes
                        + " bytes over " + iters + " iterations, budget was " + budget + " bytes/iter");
                System.exit(1);
            }
        } finally {
            w.close();
        }
    }

    private static String line(Result r) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < PHASES.length; i++) {
            if (i > 0) sb.append("  ");
            sb.append(PHASES[i]).append('=').append(r.phaseBytes[i] / r.iters);
        }
        return sb.toString();
    }

    private record Result(long[] phaseBytes, long totalBytes, int iters,
                          double nsPerIter, double checksum) {
        long perIter() { return totalBytes / iters; }
    }

    private static Result measure(Workload w, boolean baseline, int iters) {
        // Reuse one array so the measurement itself does not allocate.
        long[] bytes = new long[PHASES.length];
        double sum = 0;
        long nanos = 0;
        for (int i = 0; i < iters; i++) {
            long t0 = System.nanoTime();

            long mark = Alloc.bytes();
            sum += baseline ? w.baselineEntity() : w.optimizedEntity();
            long next = Alloc.bytes();
            bytes[0] += next - mark;
            mark = next;

            sum += baseline ? w.baselineBlockEntity() : w.optimizedBlockEntity();
            next = Alloc.bytes();
            bytes[1] += next - mark;
            mark = next;

            sum += baseline ? w.baselineChunkGen() : w.optimizedChunkGen();
            next = Alloc.bytes();
            bytes[2] += next - mark;
            mark = next;

            sum += baseline ? w.baselineNetwork() : w.optimizedNetwork();
            bytes[3] += Alloc.bytes() - mark;

            nanos += System.nanoTime() - t0;
        }
        long total = 0;
        for (long b : bytes) total += b;
        return new Result(bytes, total, iters, (double) nanos / iters, sum);
    }

    private Bench() {}
}