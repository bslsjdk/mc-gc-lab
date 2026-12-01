package dev.gclab.kernel;

import java.util.Random;

/**
 * Verifies and measures the density kernel.
 *
 * <p>Two things are checked, in this order, because the order matters:
 *
 * <ol>
 *   <li><b>Parity.</b> 200,000 adversarial scenarios (empty sets, odd tails, NaN,
 *       signed zero, subnormals, 1e300, exact touches, zero motion) are pushed
 *       through the Java reference and through the native kernel. Every output
 *       must match on the raw bit pattern of all three axes, and the hit counts
 *       must match. A single differing bit fails the run.</li>
 *   <li><b>Speed.</b> Only after parity holds is the native path allowed to be
 *       called a fast path. The benchmark reports ns/call for the Java loop, the
 *       native scalar loop and the widest vector path, and the CI gate requires a
 *       real margin at a box count a server actually sees.</li>
 * </ol>
 *
 * <p>Run with {@code -Dgclab.native=require} in CI: a build that lost its native
 * library then fails here instead of quietly benchmarking the Java loop against
 * itself and calling it a win.
 */
public final class NativeBench {

    private static final int STRIDE = 512;

    public static void main(String[] args) {
        NativeKernel.report();
        if (!NativeKernel.loaded()) {
            System.out.println("[gclab] native kernel not loaded: " + NativeKernel.reason());
            if (NativeKernel.required()) {
                throw new IllegalStateException("native kernel required but unavailable");
            }
            System.out.println("[gclab] nothing to verify, exiting");
            return;
        }

        parity();
        speed();

        System.out.println("[gclab] clamp calls java=" + Clamp.javaCalls
                + " native=" + Clamp.nativeCalls + " fallback=" + Clamp.nativeFallbacks);
    }

    // ---------------------------------------------------------------- parity

    private static void parity() {
        Random rnd = new Random(0x5EEDL);
        double[] mins = new double[3 * STRIDE];
        double[] maxs = new double[3 * STRIDE];
        double[] entmin = new double[3];
        double[] entmax = new double[3];
        double[] motion = new double[3];
        double[] ref = new double[3];
        double[] nat = new double[3];

        long cases = 0;
        long bad = 0;
        for (int iter = 0; iter < 200_000; iter++) {
            boolean adversarial = (iter & 1) == 1;
            int n = iter < 6 ? iter : rnd.nextInt(STRIDE + 1);
            fill(rnd, mins, maxs, entmin, entmax, motion, n, adversarial);

            int hr = Clamp.reference(mins, maxs, STRIDE, n, entmin, entmax, motion, ref);
            int hn = Clamp.clampNative(mins, maxs, STRIDE, n, entmin, entmax, motion, nat, 0);
            cases++;

            if (hn != hr) {
                if (bad < 5) System.out.println("hit mismatch n=" + n + " java=" + hr + " native=" + hn);
                bad++;
                continue;
            }
            for (int a = 0; a < 3; a++) {
                if (Double.doubleToRawLongBits(ref[a]) != Double.doubleToRawLongBits(nat[a])) {
                    if (bad < 5) {
                        System.out.println("bit mismatch n=" + n + " axis=" + a
                                + " java=" + ref[a] + " native=" + nat[a]);
                    }
                    bad++;
                    break;
                }
            }
        }

        System.out.println("[gclab] parity cases=" + cases + " mismatches=" + bad);
        if (bad != 0) throw new IllegalStateException("native kernel is not bit-identical to the reference");

        // One explicit case the random generator is unlikely to hit exactly.
        java.util.Arrays.fill(mins, 0.0);
        java.util.Arrays.fill(maxs, 0.0);
        mins[0] = 2.0; maxs[0] = 3.0;
        mins[STRIDE] = -1.0; maxs[STRIDE] = 1.0;
        mins[2 * STRIDE] = -1.0; maxs[2 * STRIDE] = 1.0;
        entmin[0] = 0; entmin[1] = 0; entmin[2] = 0;
        entmax[0] = 1; entmax[1] = 1; entmax[2] = 1;
        motion[0] = 5; motion[1] = 0; motion[2] = 0;
        int hr = Clamp.reference(mins, maxs, STRIDE, 1, entmin, entmax, motion, ref);
        int hn = Clamp.clampNative(mins, maxs, STRIDE, 1, entmin, entmax, motion, nat, 0);
        if (hr != hn || ref[0] != 1.0 || nat[0] != 1.0) {
            throw new IllegalStateException("touching box: java=" + ref[0] + " native=" + nat[0] + " want 1.0");
        }
        System.out.println("[gclab] parity edge case ok: touching box clips to 1.0");
    }

    private static double special(Random rnd, int pick) {
        switch (pick) {
            case 0: return 0.0;
            case 1: return -0.0;
            case 2: return Double.NaN;
            case 3: return Double.POSITIVE_INFINITY;
            case 4: return Double.NEGATIVE_INFINITY;
            case 5: return 1.0e300;
            case 6: return -1.0e300;
            case 7: return Double.MIN_VALUE;
            case 8: return 1.0e-7;
            case 9: return -1.0e-7;
            default: return rnd.nextDouble() * 2000.0 - 1000.0;
        }
    }

    private static void fill(Random rnd, double[] mins, double[] maxs,
                             double[] entmin, double[] entmax, double[] motion,
                             int n, boolean adversarial) {
        for (int axis = 0; axis < 3; axis++) {
            for (int i = 0; i < n; i++) {
                double lo, hi;
                if (adversarial && rnd.nextInt(7) == 0) {
                    lo = special(rnd, rnd.nextInt(11));
                    hi = special(rnd, rnd.nextInt(11));
                } else {
                    lo = rnd.nextDouble() * 40.0 - 20.0;
                    hi = lo + rnd.nextDouble() * 2.0;
                }
                mins[axis * STRIDE + i] = lo;
                maxs[axis * STRIDE + i] = hi;
            }
        }
        for (int axis = 0; axis < 3; axis++) {
            double c = adversarial && rnd.nextInt(5) == 0 ? special(rnd, rnd.nextInt(11))
                    : rnd.nextDouble() * 40.0 - 20.0;
            double h = adversarial && rnd.nextInt(5) == 0 ? special(rnd, rnd.nextInt(11))
                    : c + rnd.nextDouble() * 2.0;
            entmin[axis] = c;
            entmax[axis] = h;
            double m;
            if (adversarial && rnd.nextInt(4) == 0) m = special(rnd, rnd.nextInt(11));
            else if (rnd.nextInt(6) == 0) m = 0.0;
            else m = (rnd.nextDouble() - 0.5) * 6.0;
            motion[axis] = m;
        }
    }

    // ----------------------------------------------------------------- speed

    private static void speed() {
        int[] counts = {8, 32, 128, 256};
        double[] mins = new double[3 * STRIDE];
        double[] maxs = new double[3 * STRIDE];
        double[] entmin = new double[3];
        double[] entmax = new double[3];
        double[] motion = new double[3];
        double[] out = new double[3];

        Random rnd = new Random(4242);
        for (int i = 0; i < 3 * STRIDE; i++) {
            double lo = rnd.nextDouble() * 60.0 - 30.0;
            mins[i] = lo;
            maxs[i] = lo + 0.5 + rnd.nextDouble() * 1.5;
        }
        entmin[0] = -0.3; entmin[1] = 0.0; entmin[2] = -0.3;
        entmax[0] = 0.3; entmax[1] = 1.8; entmax[2] = 0.3;
        motion[0] = 0.42; motion[1] = -0.78; motion[2] = 0.31;

        int runtime = NativeKernel.runtimePaths();
        int bestPath = (runtime & NativeKernel.PATH_AVX2) != 0
                ? NativeKernel.PATH_AVX2
                : ((runtime & NativeKernel.PATH_NEON) != 0
                   ? NativeKernel.PATH_NEON : NativeKernel.PATH_SCALAR);
        System.out.println("[gclab] vector path in use: 0x" + Integer.toHexString(bestPath));

        double worstRatio = Double.MAX_VALUE;
        for (int n : counts) {
            int iters = Math.max(2000, 4_000_000 / Math.max(n, 1));

            // warmup both sides so the first measurement is not the compile
            for (int i = 0; i < 20_000; i++) {
                Clamp.reference(mins, maxs, STRIDE, n, entmin, entmax, motion, out);
                Clamp.clampNative(mins, maxs, STRIDE, n, entmin, entmax, motion, out, bestPath);
            }

            double javaNs = timeJava(mins, maxs, n, entmin, entmax, motion, out, iters);
            double nativeNs = timeNative(mins, maxs, n, entmin, entmax, motion, out, iters, bestPath);
            double scalarNs = timeNative(mins, maxs, n, entmin, entmax, motion, out,
                    Math.max(200, iters / 4), NativeKernel.PATH_SCALAR);

            double ratio = javaNs / nativeNs;
            if (n >= 128) worstRatio = Math.min(worstRatio, ratio);
            System.out.printf(java.util.Locale.ROOT,
                    "[gclab] clamp n=%d java=%.1fns native=%.1fns native_scalar=%.1fns speedup=%.2fx%n",
                    n, javaNs, nativeNs, scalarNs, ratio);
        }

        if (worstRatio < 1.3) {
            throw new IllegalStateException("native kernel is only " + worstRatio
                    + "x faster at n>=128: not worth a native dependency");
        }
        System.out.printf(java.util.Locale.ROOT, "[gclab] native clamp accepted: worst speedup at n>=128 is %.2fx%n",
                worstRatio);
    }

    private static double timeJava(double[] mins, double[] maxs, int n,
                                   double[] entmin, double[] entmax, double[] motion,
                                   double[] out, int iters) {
        long sink = 0;
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            sink += Clamp.reference(mins, maxs, STRIDE, n, entmin, entmax, motion, out);
        }
        long t1 = System.nanoTime();
        if (sink == Long.MIN_VALUE) System.out.println("sink " + sink);
        return (t1 - t0) / (double) iters;
    }

    private static double timeNative(double[] mins, double[] maxs, int n,
                                     double[] entmin, double[] entmax, double[] motion,
                                     double[] out, int iters, int path) {
        long sink = 0;
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            sink += Clamp.clampNative(mins, maxs, STRIDE, n, entmin, entmax, motion, out, path);
        }
        long t1 = System.nanoTime();
        if (sink == Long.MIN_VALUE) System.out.println("sink " + sink);
        return (t1 - t0) / (double) iters;
    }
}