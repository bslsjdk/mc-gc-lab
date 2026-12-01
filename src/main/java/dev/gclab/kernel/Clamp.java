package dev.gclab.kernel;

/**
 * The reference implementation of the density kernel, plus dispatch to the native
 * one when it is available.
 *
 * <p>The reference is not a fallback for convenience, it is the definition. The C
 * kernel has to agree with this method bit for bit on every input, and the CI
 * harness proves that on NaN, signed zero, subnormals, exact touches and huge
 * magnitudes. If the two ever disagree, the native path is wrong even when its
 * answer looks more sensible.
 *
 * <p>Semantics, per axis {@code a} with {@code o1=(a+1)%3}, {@code o2=(a+2)%3}:
 * <pre>
 *   mv = motion[a]
 *   for each box i that strictly overlaps the entity on o1 and o2:
 *     if mv &gt; 0: cand = mins[a][i] - entmax[a]; keep if cand &gt;= -EPS and cand &lt; mv
 *     if mv &lt; 0: cand = maxs[a][i] - entmin[a]; keep if cand &lt;= +EPS and cand &gt; mv
 *   out[a] = mv
 * </pre>
 *
 * <p>That is exactly the shape of {@code AABB#collide} in the game: motion is
 * clipped by the nearest face in the direction of travel, boxes that do not
 * overlap on the other two axes are ignored, and a small epsilon keeps an entity
 * from sticking to a face it is already touching.
 *
 * <p>Allocation free. No boxing, no streams, no temporaries.
 */
public final class Clamp {

    public static final double EPS = 1.0e-7;

    /** Counters, so a benchmark can prove the native path actually ran. */
    public static long javaCalls;
    public static long nativeCalls;
    public static long nativeFallbacks;

    private Clamp() {}

    /**
     * Zero normalisation, mirrored from the C kernel.
     *
     * <p>IEEE comparison treats {@code +0.0} and {@code -0.0} as equal, so "minimum"
     * is ambiguous when both are candidates: a sequential scan keeps whichever it met
     * first, a vector reduction keeps whichever the blend order favours. That is an
     * ordering dependency, not a rounding difference, and it made the batch path
     * disagree with this reference on 936 of 200,000 adversarial cases.
     *
     * <p>The contract is therefore: a clipped motion that lands on zero is reported
     * as {@code +0.0}, always, in every implementation. Downstream code compares the
     * value numerically, where the sign of zero is invisible, so this cannot change
     * behaviour -- it only makes the result independent of evaluation order.
     */
    static double normZero(double v) { return v == 0.0 ? 0.0 : v; }

    /**
     * Java reference. {@code mins}/{@code maxs} are three contiguous arrays of
     * length {@code 3*stride}; only the first {@code n} entries of each are read.
     *
     * @return number of axes whose motion was clipped
     */
    public static int reference(double[] mins, double[] maxs, int stride, int n,
                                double[] entmin, double[] entmax,
                                double[] motion, double[] out) {
        javaCalls++;
        out[0] = normZero(motion[0]);
        out[1] = normZero(motion[1]);
        out[2] = normZero(motion[2]);
        int hits = 0;
        for (int a = 0; a < 3; a++) {
            int o1 = (a + 1) % 3;
            int o2 = (a + 2) % 3;
            double lo1 = entmin[o1], hi1 = entmax[o1];
            double lo2 = entmin[o2], hi2 = entmax[o2];
            double eminA = entmin[a], emaxA = entmax[a];
            int baseA = a * stride, base1 = o1 * stride, base2 = o2 * stride;
            double mv = out[a];

            if (mv > 0.0) {
                for (int i = 0; i < n; i++) {
                    if (!(lo1 < maxs[base1 + i] && hi1 > mins[base1 + i])) continue;
                    if (!(lo2 < maxs[base2 + i] && hi2 > mins[base2 + i])) continue;
                    double cand = mins[baseA + i] - emaxA;
                    if (cand >= -EPS && cand < mv) mv = cand;
                }
            } else if (mv < 0.0) {
                for (int i = 0; i < n; i++) {
                    if (!(lo1 < maxs[base1 + i] && hi1 > mins[base1 + i])) continue;
                    if (!(lo2 < maxs[base2 + i] && hi2 > mins[base2 + i])) continue;
                    double cand = maxs[baseA + i] - eminA;
                    if (cand <= EPS && cand > mv) mv = cand;
                }
            }
            if (mv != out[a]) hits++;
            out[a] = normZero(mv);
        }
        return hits;
    }

    /**
     * Native when it is loaded and the request fits, reference otherwise.
     *
     * <p>The fallback is silent on purpose <em>only</em> when the mode is
     * {@code auto}: a server without the right library should still run. In
     * {@code require} mode {@link NativeKernel} has already thrown at startup, so
     * this method cannot quietly do less than it claims.
     */
    public static int clamp(double[] mins, double[] maxs, int stride, int n,
                            double[] entmin, double[] entmax,
                            double[] motion, double[] out) {
        if (!NativeKernel.loaded()) {
            nativeFallbacks++;
            return reference(mins, maxs, stride, n, entmin, entmax, motion, out);
        }
        int hits = NativeKernel.clampSoa0(mins, maxs, stride, n, entmin, entmax, motion, out, 0);
        if (hits < 0) {
            nativeFallbacks++;
            return reference(mins, maxs, stride, n, entmin, entmax, motion, out);
        }
        nativeCalls++;
        return hits;
    }

    /** Forces the native path, for the parity harness. Returns -1 if unavailable. */
    public static int clampNative(double[] mins, double[] maxs, int stride, int n,
                                  double[] entmin, double[] entmax,
                                  double[] motion, double[] out, int path) {
        if (!NativeKernel.loaded()) return -1;
        int hits = NativeKernel.clampSoa0(mins, maxs, stride, n, entmin, entmax, motion, out, path);
        if (hits >= 0) nativeCalls++;
        return hits;
    }

    // ------------------------------------------------------------------ batch

    /**
     * Java reference for the batch shape: every entity resolved against the same
     * box set, one after another, exactly as the native batch entry point does.
     */
    public static int referenceBatch(double[] mins, double[] maxs, int stride, int n,
                                     double[] entmin, double[] entmax,
                                     double[] motion, double[] out, int batch) {
        javaCalls++;
        int hits = 0;
        for (int b = 0; b < batch; b++) {
            int base = b * 3;
            for (int a = 0; a < 3; a++) {
                int o1 = (a + 1) % 3;
                int o2 = (a + 2) % 3;
                double lo1 = entmin[base + o1], hi1 = entmax[base + o1];
                double lo2 = entmin[base + o2], hi2 = entmax[base + o2];
                double eminA = entmin[base + a], emaxA = entmax[base + a];
                int bA = a * stride, b1 = o1 * stride, b2 = o2 * stride;
                double mv = motion[base + a];

                if (mv > 0.0) {
                    for (int i = 0; i < n; i++) {
                        if (!(lo1 < maxs[b1 + i] && hi1 > mins[b1 + i])) continue;
                        if (!(lo2 < maxs[b2 + i] && hi2 > mins[b2 + i])) continue;
                        double cand = mins[bA + i] - emaxA;
                        if (cand >= -EPS && cand < mv) mv = cand;
                    }
                } else if (mv < 0.0) {
                    for (int i = 0; i < n; i++) {
                        if (!(lo1 < maxs[b1 + i] && hi1 > mins[b1 + i])) continue;
                        if (!(lo2 < maxs[b2 + i] && hi2 > mins[b2 + i])) continue;
                        double cand = maxs[bA + i] - eminA;
                        if (cand <= EPS && cand > mv) mv = cand;
                    }
                }
                if (mv != motion[base + a]) hits++;
                out[base + a] = normZero(mv);
            }
        }
        return hits;
    }

    /** Native batch when available, reference otherwise. */
    public static int clampBatch(double[] mins, double[] maxs, int stride, int n,
                                 double[] entmin, double[] entmax,
                                 double[] motion, double[] out, int batch) {
        if (!NativeKernel.loaded()) {
            nativeFallbacks++;
            return referenceBatch(mins, maxs, stride, n, entmin, entmax, motion, out, batch);
        }
        int hits = NativeKernel.clampBatch0(mins, maxs, stride, n, entmin, entmax, motion, out, batch, 0);
        if (hits < 0) {
            nativeFallbacks++;
            return referenceBatch(mins, maxs, stride, n, entmin, entmax, motion, out, batch);
        }
        nativeCalls++;
        return hits;
    }

    /** Forces the native batch path, for the parity harness. Returns -1 if unavailable. */
    public static int clampBatchNative(double[] mins, double[] maxs, int stride, int n,
                                       double[] entmin, double[] entmax,
                                       double[] motion, double[] out, int batch, int path) {
        if (!NativeKernel.loaded()) return -1;
        int hits = NativeKernel.clampBatch0(mins, maxs, stride, n, entmin, entmax, motion, out, batch, path);
        if (hits >= 0) nativeCalls++;
        return hits;
    }

    public static void report() {
        System.out.println("[gclab] clamp calls java=" + javaCalls
                + " native=" + nativeCalls + " fallback=" + nativeFallbacks
                + " backend=" + (NativeKernel.loaded() ? "native" : "java"));
    }
}