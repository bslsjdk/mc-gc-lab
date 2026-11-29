package dev.gclab.core;

import java.util.Locale;

/**
 * Runs both implementations, warms them up, then reports bytes allocated per
 * iteration and nanoseconds per iteration. Exits non-zero when the optimized
 * path allocates more than the configured budget.
 */
public final class Bench {

    public static void main(String[] args) {
        int warmup = Integer.getInteger("gclab.warmup", 200);
        int iters = Integer.getInteger("gclab.iters", 400);
        long budget = Long.getLong("gclab.budgetBytes", 0L);

        System.out.println("alloc_supported=" + Alloc.supported());
        System.out.println("warmup=" + warmup + " iters=" + iters);

        Workload w = new Workload(42);

        for (int i = 0; i < warmup; i++) {
            w.baseline();
            w.optimized();
        }

        Result base = measure(w, true, iters);
        Result opt = measure(w, false, iters);

        double ratio = base.bytesPerIter == 0 ? 0 : (double) opt.bytesPerIter / base.bytesPerIter;
        double speedup = opt.nsPerIter == 0 ? 0 : (double) base.nsPerIter / opt.nsPerIter;

        System.out.printf(Locale.ROOT, "baseline  bytes/iter=%,d  ns/iter=%,.0f%n",
                base.bytesPerIter, base.nsPerIter);
        System.out.printf(Locale.ROOT, "optimized bytes/iter=%,d  ns/iter=%,.0f%n",
                opt.bytesPerIter, opt.nsPerIter);
        System.out.printf(Locale.ROOT, "alloc_ratio=%.4f  speedup=%.3fx%n", ratio, speedup);
        System.out.printf(Locale.ROOT, "checksums_equal=%s%n", base.checksum == opt.checksum);

        boolean ok = base.checksum == opt.checksum && opt.bytesPerIter <= budget;
        System.out.println(ok ? "BENCH_RESULT=PASS" : "BENCH_RESULT=FAIL");
        if (!ok) {
            System.err.println("optimized path allocated " + opt.bytesPerIter
                    + " bytes/iter, budget was " + budget);
            System.exit(1);
        }
    }

    private record Result(long bytesPerIter, double nsPerIter, double checksum) {}

    private static Result measure(Workload w, boolean baseline, int iters) {
        double sum = 0;
        long bytes = 0;
        long nanos = 0;
        for (int i = 0; i < iters; i++) {
            long b0 = Alloc.bytes();
            long t0 = System.nanoTime();
            sum += baseline ? w.baseline() : w.optimized();
            long t1 = System.nanoTime();
            long b1 = Alloc.bytes();
            bytes += (b1 - b0);
            nanos += (t1 - t0);
        }
        return new Result(bytes / iters, (double) nanos / iters, sum);
    }

    private Bench() {}
}
