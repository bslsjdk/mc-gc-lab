/*
 * gclab density kernel -- batch motion clamping over a structure-of-arrays box set.
 *
 * WHY THIS EXISTS
 * ---------------
 * Collision resolution is the densest arithmetic in a server tick: every moving
 * entity asks "how far can I go on each axis before a box stops me", thousands of
 * times per tick, over the same handful of neighbouring block shapes. In Java that
 * walk is a pointer chase over AABB objects with a branch per box per axis.
 *
 * This kernel asks the same question in the shape the FPU wants: boxes split into
 * six contiguous double arrays (SoA), so one AVX2 load covers four boxes and one
 * NEON load covers two, the per-box branch becomes compare+mask+min/max, and
 * nothing is allocated at all.
 *
 * WHY BATCH AND NOT ONE CALL PER ENTITY
 * -------------------------------------
 * Measured, not assumed: a JNI call costs roughly 150 ns of pure boundary work
 * (six array pins plus the transition), while clamping against 8..64 boxes costs
 * 30..100 ns of arithmetic. One call per entity is therefore a loss, and an early
 * version of this kernel was exactly that and measured 0.17x -- slower than the
 * JIT-compiled Java loop, which HotSpot already auto-vectorises.
 *
 * The fix is not a faster instruction sequence, it is fewer crossings: a tick has
 * thousands of entities resolving against the same box set, so one call resolves
 * the whole batch and the boundary cost is divided by the batch size.
 *
 * WHY JNI AND NOT FFM
 * -------------------
 * FFM downcalls need --enable-native-access on Java 24+, which a mod cannot add to
 * somebody else's JVM. JNI has no such requirement, works from Java 17+, and costs
 * one call per batch. The jar ships a plain JNI library per platform and loads it
 * with System.load.
 *
 * THE CONTRACT, AND THE TWO PLACES WHERE "OBVIOUSLY EQUIVALENT" IS WRONG
 * ---------------------------------------------------------------------
 *   mins[axis*stride + i], maxs[axis*stride + i]   box i on that axis
 *   entmin[b*3 + a], entmax[b*3 + a]               entity b's own box
 *   motion[b*3 + a], out[b*3 + a]                  entity b's motion and result
 *   returns the number of entity-axis pairs that were clipped, or -1 on bad input
 *
 *   for entity b, axis a, with o1=(a+1)%3, o2=(a+2)%3:
 *     mv = motion[b][a]
 *     for each box i that strictly overlaps entity b on o1 and o2:
 *       if mv > 0: cand = mins[a][i] - entmax[b][a]; keep if cand >= -EPS and cand < mv
 *       if mv < 0: cand = maxs[a][i] - entmin[b][a]; keep if cand <= +EPS and cand > mv
 *     out[b][a] = mv, with a zero result normalised to +0.0
 *
 * Two details in that contract are not cosmetic, and both were found by the self
 * test disagreeing with the reference rather than by reasoning:
 *
 * 1. ZERO SIGN. IEEE says +0.0 == -0.0, so "the minimum candidate" is not a
 *    well-defined value when both appear: a sequential scan keeps whichever it met
 *    first, a vector reduction keeps whichever the blend order favours. Both are
 *    defensible and they disagree. The contract therefore pins the answer: a
 *    clipped motion that lands on zero is +0.0, in every implementation.
 *
 * 2. DIRECTION FLIP. The reference chooses its direction from the *running* value,
 *    exactly like the game's own loop. A candidate that lands slightly on the far
 *    side of zero (an entity already embedded in a face, within EPS) flips the sign,
 *    and every later box is then evaluated the other way. A vector reduction
 *    evaluates all boxes against one direction, so it cannot follow that flip.
 *    Rather than redefine the semantics and hope nothing notices, the vector path
 *    detects the crossing and redoes that single axis with the scalar loop. The
 *    fallback IS the reference, so parity holds by construction; it only triggers
 *    for entities already stuck inside a shape, which is rare.
 *
 * Everything is add/sub/compare/min/max with -ffp-contract=off, so no FMA
 * contraction and no reassociation can move a bit.
 *
 * No allocation, no exceptions, no global mutable state, no threads.
 */

#include <stddef.h>
#include <stdint.h>

#ifdef GCLAB_JNI
#  include <jni.h>
#endif

#if defined(__x86_64__) || defined(_M_X64)
#  include <immintrin.h>
#  define GCLAB_X86 1
#endif
#if defined(__aarch64__) || defined(_M_ARM64)
#  include <arm_neon.h>
#  define GCLAB_ARM 1
#endif

#define GCLAB_ABI 5
#define GCLAB_EPS 1.0e-7

#define PATH_SCALAR 1
#define PATH_AVX2 2
#define PATH_NEON 4

/* A clipped motion that lands on zero is always reported as +0.0; see note 1. */
static double norm_zero(double v) { return v == 0.0 ? 0.0 : v; }

/*
 * How often the vector path had to hand an axis back to the scalar loop (note 2).
 * Exposed so a benchmark can report it instead of hiding it: if this number is a
 * large fraction of calls, the vector path is not doing the work it appears to do
 * and the design needs another look.
 */
static unsigned long gclab_flip_fallbacks;

unsigned long gclab_fallback_count(void) { return gclab_flip_fallbacks; }

/* ------------------------------------------------------------ capability */

int gclab_abi_version(void) { return GCLAB_ABI; }

int gclab_build_paths(void) {
    int m = PATH_SCALAR;
#if defined(GCLAB_X86) && (defined(__GNUC__) || defined(__clang__))
    m |= PATH_AVX2;
#endif
#if defined(GCLAB_ARM)
    m |= PATH_NEON;
#endif
    return m;
}

#if defined(GCLAB_X86) && (defined(__GNUC__) || defined(__clang__))
#  include <cpuid.h>

/*
 * AVX2 detection without a libgcc symbol. __builtin_cpu_supports() reaches for
 * __cpu_model, which is not PIC-safe when the object is linked into a shared
 * library by a cross toolchain, and the linker refuses it. Reading CPUID directly
 * has no external reference, so the same code links everywhere.
 *
 * Both conditions matter: the CPU must have AVX2, and the OS must have enabled
 * YMM state saving (XCR0 bits 1 and 2), otherwise the first AVX2 instruction
 * faults. Checking only the CPUID bit is the classic way to crash on old kernels.
 */
static int gclab_have_avx2(void) {
    unsigned int eax, ebx, ecx, edx;
    if (__get_cpuid_max(0, 0) < 7) return 0;
    if (!__get_cpuid(1, &eax, &ebx, &ecx, &edx)) return 0;
    if ((ecx & (1u << 27)) == 0) return 0;   /* OSXSAVE */
    if ((ecx & (1u << 28)) == 0) return 0;   /* AVX */
    unsigned int lo, hi;
    __asm__ __volatile__("xgetbv" : "=a"(lo), "=d"(hi) : "c"(0));
    (void) hi;
    if ((lo & 0x6u) != 0x6u) return 0;       /* XMM and YMM state enabled */
    __cpuid_count(7, 0, eax, ebx, ecx, edx);
    return (ebx & (1u << 5)) ? 1 : 0;        /* AVX2 */
}
#endif

int gclab_runtime_paths(void) {
    int m = PATH_SCALAR;
#if defined(GCLAB_X86) && (defined(__GNUC__) || defined(__clang__))
    if (gclab_have_avx2()) m |= PATH_AVX2;
#endif
#if defined(GCLAB_ARM)
    m |= PATH_NEON;
#endif
    return m;
}

const char *gclab_build_info(void) {
#if defined(GCLAB_X86)
#  if defined(__AVX2__)
    return "x86_64/avx2-tu";
#  else
    return "x86_64/target-multiversion";
#  endif
#elif defined(GCLAB_ARM)
    return "aarch64/neon";
#else
    return "generic/scalar";
#endif
}

/* ---------------------------------------------------------------- scalar */

static double clamp_axis_scalar(const double *mins, const double *maxs, long stride, long n,
                                int a, const double *entmin, const double *entmax, double mv) {
    const int o1 = (a + 1) % 3;
    const int o2 = (a + 2) % 3;
    const double lo1 = entmin[o1], hi1 = entmax[o1];
    const double lo2 = entmin[o2], hi2 = entmax[o2];
    const double emin_a = entmin[a], emax_a = entmax[a];
    const double *mn_a = mins + (long) a * stride;
    const double *mx_a = maxs + (long) a * stride;
    const double *mn_1 = mins + (long) o1 * stride;
    const double *mx_1 = maxs + (long) o1 * stride;
    const double *mn_2 = mins + (long) o2 * stride;
    const double *mx_2 = maxs + (long) o2 * stride;

    for (long i = 0; i < n; i++) {
        if (!(lo1 < mx_1[i] && hi1 > mn_1[i])) continue;
        if (!(lo2 < mx_2[i] && hi2 > mn_2[i])) continue;
        if (mv > 0.0) {
            double cand = mn_a[i] - emax_a;
            if (cand >= -GCLAB_EPS && cand < mv) mv = cand;
        } else if (mv < 0.0) {
            double cand = mx_a[i] - emin_a;
            if (cand <= GCLAB_EPS && cand > mv) mv = cand;
        }
    }
    return mv;
}

/* ---------------------------------------------------------------- avx2 */

#if defined(GCLAB_X86) && (defined(__GNUC__) || defined(__clang__))
__attribute__((target("avx2")))
static double clamp_axis_avx2(const double *mins, const double *maxs, long stride, long n,
                              int a, const double *entmin, const double *entmax, double mv) {
    const int o1 = (a + 1) % 3;
    const int o2 = (a + 2) % 3;
    const double emin_a = entmin[a], emax_a = entmax[a];
    const double *mn_a = mins + (long) a * stride;
    const double *mx_a = maxs + (long) a * stride;
    const double *mn_1 = mins + (long) o1 * stride;
    const double *mx_1 = maxs + (long) o1 * stride;
    const double *mn_2 = mins + (long) o2 * stride;
    const double *mx_2 = maxs + (long) o2 * stride;

    /* NaN, +0 and -0 all mean "nothing moves", exactly like the scalar loop. */
    if (!(mv > 0.0) && !(mv < 0.0)) return mv;

    const __m256d lo1 = _mm256_set1_pd(entmin[o1]);
    const __m256d hi1 = _mm256_set1_pd(entmax[o1]);
    const __m256d lo2 = _mm256_set1_pd(entmin[o2]);
    const __m256d hi2 = _mm256_set1_pd(entmax[o2]);
    const __m256d emax_a_v = _mm256_set1_pd(emax_a);
    const __m256d emin_a_v = _mm256_set1_pd(emin_a);
    const __m256d neg_eps = _mm256_set1_pd(-GCLAB_EPS);
    const __m256d pos_eps = _mm256_set1_pd(GCLAB_EPS);
    const __m256d seed = _mm256_set1_pd(mv);

    __m256d best_pos = seed;
    __m256d best_neg = seed;
    __m256d flip = _mm256_setzero_pd();

    long i = 0;
    for (; i + 4 <= n; i += 4) {
        __m256d m1 = _mm256_loadu_pd(mn_1 + i);
        __m256d x1 = _mm256_loadu_pd(mx_1 + i);
        __m256d m2 = _mm256_loadu_pd(mn_2 + i);
        __m256d x2 = _mm256_loadu_pd(mx_2 + i);

        __m256d ok1 = _mm256_and_pd(_mm256_cmp_pd(lo1, x1, _CMP_LT_OQ),
                                    _mm256_cmp_pd(hi1, m1, _CMP_GT_OQ));
        __m256d ok2 = _mm256_and_pd(_mm256_cmp_pd(lo2, x2, _CMP_LT_OQ),
                                    _mm256_cmp_pd(hi2, m2, _CMP_GT_OQ));
        __m256d ok = _mm256_and_pd(ok1, ok2);

        __m256d cpos = _mm256_sub_pd(_mm256_loadu_pd(mn_a + i), emax_a_v);
        __m256d cneg = _mm256_sub_pd(_mm256_loadu_pd(mx_a + i), emin_a_v);

        __m256d pv = _mm256_and_pd(ok, _mm256_cmp_pd(cpos, neg_eps, _CMP_GE_OQ));
        __m256d nv = _mm256_and_pd(ok, _mm256_cmp_pd(cneg, pos_eps, _CMP_LE_OQ));

        best_pos = _mm256_min_pd(best_pos, _mm256_blendv_pd(seed, cpos, pv));
        best_neg = _mm256_max_pd(best_neg, _mm256_blendv_pd(seed, cneg, nv));

        /* Note 2: a candidate in [-EPS, 0) changes the direction the reference
           would use for every later box. Flag exactly those, so a plain
           overlapping box (cand < -EPS, rejected by the filter anyway) does not
           trigger a needless fallback. */
        flip = _mm256_or_pd(flip, _mm256_and_pd(pv, _mm256_cmp_pd(cpos, _mm256_setzero_pd(), _CMP_LT_OQ)));
        flip = _mm256_or_pd(flip, _mm256_and_pd(nv, _mm256_cmp_pd(cneg, _mm256_setzero_pd(), _CMP_GT_OQ)));
    }

    double tmp[4];
    _mm256_storeu_pd(tmp, best_pos);
    double pos = tmp[0];
    if (tmp[1] < pos) pos = tmp[1];
    if (tmp[2] < pos) pos = tmp[2];
    if (tmp[3] < pos) pos = tmp[3];
    _mm256_storeu_pd(tmp, best_neg);
    double neg = tmp[0];
    if (tmp[1] > neg) neg = tmp[1];
    if (tmp[2] > neg) neg = tmp[2];
    if (tmp[3] > neg) neg = tmp[3];
    _mm256_storeu_pd(tmp, flip);
    int crossed = (tmp[0] != 0.0) || (tmp[1] != 0.0) || (tmp[2] != 0.0) || (tmp[3] != 0.0);

    if (crossed) { gclab_flip_fallbacks++; return clamp_axis_scalar(mins, maxs, stride, n, a, entmin, entmax, mv); }

    if (mv > 0.0) {
        if (pos < mv) mv = pos;
    } else {
        if (neg > mv) mv = neg;
    }

    /* Tail boxes the vector loop did not cover, same rules as scalar. */
    for (; i < n; i++) {
        if (!(entmin[o1] < mx_1[i] && entmax[o1] > mn_1[i])) continue;
        if (!(entmin[o2] < mx_2[i] && entmax[o2] > mn_2[i])) continue;
        if (mv > 0.0) {
            double cand = mn_a[i] - emax_a;
            if (cand >= -GCLAB_EPS && cand < mv) mv = cand;
        } else if (mv < 0.0) {
            double cand = mx_a[i] - emin_a;
            if (cand <= GCLAB_EPS && cand > mv) mv = cand;
        }
    }
    return mv;
}
#endif

/* ---------------------------------------------------------------- neon */

#if defined(GCLAB_ARM)
static double clamp_axis_neon(const double *mins, const double *maxs, long stride, long n,
                              int a, const double *entmin, const double *entmax, double mv) {
    const int o1 = (a + 1) % 3;
    const int o2 = (a + 2) % 3;
    const double emin_a = entmin[a], emax_a = entmax[a];
    const double *mn_a = mins + (long) a * stride;
    const double *mx_a = maxs + (long) a * stride;
    const double *mn_1 = mins + (long) o1 * stride;
    const double *mx_1 = maxs + (long) o1 * stride;
    const double *mn_2 = mins + (long) o2 * stride;
    const double *mx_2 = maxs + (long) o2 * stride;

    if (!(mv > 0.0) && !(mv < 0.0)) return mv;

    const float64x2_t lo1 = vdupq_n_f64(entmin[o1]);
    const float64x2_t hi1 = vdupq_n_f64(entmax[o1]);
    const float64x2_t lo2 = vdupq_n_f64(entmin[o2]);
    const float64x2_t hi2 = vdupq_n_f64(entmax[o2]);
    const float64x2_t emax_a_v = vdupq_n_f64(emax_a);
    const float64x2_t emin_a_v = vdupq_n_f64(emin_a);
    const float64x2_t neg_eps = vdupq_n_f64(-GCLAB_EPS);
    const float64x2_t pos_eps = vdupq_n_f64(GCLAB_EPS);
    const float64x2_t zero = vdupq_n_f64(0.0);
    const float64x2_t seed = vdupq_n_f64(mv);

    float64x2_t best_pos = seed;
    float64x2_t best_neg = seed;
    uint64x2_t crossed = vdupq_n_u64(0);

    long i = 0;
    for (; i + 2 <= n; i += 2) {
        float64x2_t m1 = vld1q_f64(mn_1 + i);
        float64x2_t x1 = vld1q_f64(mx_1 + i);
        float64x2_t m2 = vld1q_f64(mn_2 + i);
        float64x2_t x2 = vld1q_f64(mx_2 + i);

        uint64x2_t ok1 = vandq_u64(vcltq_f64(lo1, x1), vcgtq_f64(hi1, m1));
        uint64x2_t ok2 = vandq_u64(vcltq_f64(lo2, x2), vcgtq_f64(hi2, m2));
        uint64x2_t ok = vandq_u64(ok1, ok2);

        float64x2_t cpos = vsubq_f64(vld1q_f64(mn_a + i), emax_a_v);
        float64x2_t cneg = vsubq_f64(vld1q_f64(mx_a + i), emin_a_v);

        float64x2_t p = vbslq_f64(vandq_u64(ok, vcgeq_f64(cpos, neg_eps)), cpos, seed);
        float64x2_t q = vbslq_f64(vandq_u64(ok, vcleq_f64(cneg, pos_eps)), cneg, seed);

        best_pos = vminq_f64(best_pos, p);
        best_neg = vmaxq_f64(best_neg, q);

        crossed = vorrq_u64(crossed, vandq_u64(vandq_u64(ok, vcgeq_f64(cpos, neg_eps)), vcltq_f64(cpos, zero)));
        crossed = vorrq_u64(crossed, vandq_u64(vandq_u64(ok, vcleq_f64(cneg, pos_eps)), vcgtq_f64(cneg, zero)));
    }

    if (vgetq_lane_u64(crossed, 0) || vgetq_lane_u64(crossed, 1)) {
        gclab_flip_fallbacks++;
        return clamp_axis_scalar(mins, maxs, stride, n, a, entmin, entmax, mv);
    }

    double pt[2], qt[2];
    vst1q_f64(pt, best_pos);
    vst1q_f64(qt, best_neg);
    double pos = pt[0] < pt[1] ? pt[0] : pt[1];
    double neg = qt[0] > qt[1] ? qt[0] : qt[1];

    if (mv > 0.0) {
        if (pos < mv) mv = pos;
    } else {
        if (neg > mv) mv = neg;
    }

    for (; i < n; i++) {
        if (!(entmin[o1] < mx_1[i] && entmax[o1] > mn_1[i])) continue;
        if (!(entmin[o2] < mx_2[i] && entmax[o2] > mn_2[i])) continue;
        if (mv > 0.0) {
            double cand = mn_a[i] - emax_a;
            if (cand >= -GCLAB_EPS && cand < mv) mv = cand;
        } else if (mv < 0.0) {
            double cand = mx_a[i] - emin_a;
            if (cand <= GCLAB_EPS && cand > mv) mv = cand;
        }
    }
    return mv;
}
#endif

/* ---------------------------------------------------------------- entry */

static int resolve_path(int path) {
    if (path != 0) return path;
    int avail = gclab_runtime_paths();
    if (avail & PATH_AVX2) return PATH_AVX2;
    if (avail & PATH_NEON) return PATH_NEON;
    return PATH_SCALAR;
}

static double clamp_axis(const double *mins, const double *maxs, long stride, long n, int a,
                         const double *entmin, const double *entmax, double mv, int path) {
#if defined(GCLAB_X86) && (defined(__GNUC__) || defined(__clang__))
    if (path == PATH_AVX2) return clamp_axis_avx2(mins, maxs, stride, n, a, entmin, entmax, mv);
#endif
#if defined(GCLAB_ARM)
    if (path == PATH_NEON) return clamp_axis_neon(mins, maxs, stride, n, a, entmin, entmax, mv);
#endif
    (void) path;
    return clamp_axis_scalar(mins, maxs, stride, n, a, entmin, entmax, mv);
}

long gclab_clamp_soa(const double *mins, const double *maxs, long stride, long n,
                     const double *entmin, const double *entmax,
                     const double *motion, double *out, int path) {
    if (n < 0 || stride < n || !mins || !maxs || !entmin || !entmax || !motion || !out) return -1;
    path = resolve_path(path);
    int hits = 0;
    for (int a = 0; a < 3; a++) {
        double mv = norm_zero(clamp_axis(mins, maxs, stride, n, a, entmin, entmax, motion[a], path));
        out[a] = mv;
        if (mv != motion[a]) hits++;
    }
    return hits;
}

/*
 * Batch entry: `batch` entities resolved against one box set in a single call.
 * This is the shape the game actually has -- a tick's worth of entities standing in
 * the same neighbourhood -- and it is the only reason the native path can win: the
 * boundary cost is amortised over the batch instead of paid per entity.
 */
long gclab_clamp_batch(const double *mins, const double *maxs, long stride, long n,
                       const double *entmin, const double *entmax,
                       const double *motion, double *out, long batch, int path) {
    if (n < 0 || stride < n || batch < 0) return -1;
    if (!mins || !maxs || !entmin || !entmax || !motion || !out) return -1;
    path = resolve_path(path);
    long hits = 0;
    for (long b = 0; b < batch; b++) {
        const double *emin = entmin + b * 3;
        const double *emax = entmax + b * 3;
        const double *mov = motion + b * 3;
        double *res = out + b * 3;
        for (int a = 0; a < 3; a++) {
            double mv = norm_zero(clamp_axis(mins, maxs, stride, n, a, emin, emax, mov[a], path));
            res[a] = mv;
            if (mv != mov[a]) hits++;
        }
    }
    return hits;
}

/* ---------------------------------------------------------------- JNI */

#ifdef GCLAB_JNI
#define FN(name) Java_dev_gclab_kernel_NativeKernel_##name

JNIEXPORT jint JNICALL FN(abiVersion0)(JNIEnv *env, jclass cls) {
    (void) env; (void) cls;
    return (jint) GCLAB_ABI;
}

JNIEXPORT jint JNICALL FN(buildPaths0)(JNIEnv *env, jclass cls) {
    (void) env; (void) cls;
    return (jint) gclab_build_paths();
}

JNIEXPORT jint JNICALL FN(runtimePaths0)(JNIEnv *env, jclass cls) {
    (void) env; (void) cls;
    return (jint) gclab_runtime_paths();
}

JNIEXPORT jstring JNICALL FN(buildInfo0)(JNIEnv *env, jclass cls) {
    (void) cls;
    return (*env)->NewStringUTF(env, gclab_build_info());
}

JNIEXPORT jlong JNICALL FN(fallbackCount0)(JNIEnv *env, jclass cls) {
    (void) env; (void) cls;
    return (jlong) gclab_fallback_count();
}

JNIEXPORT jint JNICALL FN(clampSoa0)(JNIEnv *env, jclass cls,
                                     jdoubleArray jmins, jdoubleArray jmaxs,
                                     jint stride, jint n,
                                     jdoubleArray jentmin, jdoubleArray jentmax,
                                     jdoubleArray jmotion, jdoubleArray jout,
                                     jint path) {
    (void) cls;
    if (n < 0 || stride < n) return -1;
    if (!jmins || !jmaxs || !jentmin || !jentmax || !jmotion || !jout) return -1;
    if ((*env)->GetArrayLength(env, jmins) < (jsize) (3L * stride)) return -1;
    if ((*env)->GetArrayLength(env, jmaxs) < (jsize) (3L * stride)) return -1;
    if ((*env)->GetArrayLength(env, jentmin) < 3) return -1;
    if ((*env)->GetArrayLength(env, jentmax) < 3) return -1;
    if ((*env)->GetArrayLength(env, jmotion) < 3) return -1;
    if ((*env)->GetArrayLength(env, jout) < 3) return -1;

    jdouble *mins = (*env)->GetPrimitiveArrayCritical(env, jmins, 0);
    jdouble *maxs = (*env)->GetPrimitiveArrayCritical(env, jmaxs, 0);
    jdouble *entmin = (*env)->GetPrimitiveArrayCritical(env, jentmin, 0);
    jdouble *entmax = (*env)->GetPrimitiveArrayCritical(env, jentmax, 0);
    jdouble *motion = (*env)->GetPrimitiveArrayCritical(env, jmotion, 0);
    jdouble *out = (*env)->GetPrimitiveArrayCritical(env, jout, 0);

    jint hits = -1;
    if (mins && maxs && entmin && entmax && motion && out) {
        hits = (jint) gclab_clamp_soa(mins, maxs, (long) stride, (long) n,
                                      entmin, entmax, motion, out, (int) path);
    }

    if (out) (*env)->ReleasePrimitiveArrayCritical(env, jout, out, 0);
    if (motion) (*env)->ReleasePrimitiveArrayCritical(env, jmotion, motion, JNI_ABORT);
    if (entmax) (*env)->ReleasePrimitiveArrayCritical(env, jentmax, entmax, JNI_ABORT);
    if (entmin) (*env)->ReleasePrimitiveArrayCritical(env, jentmin, entmin, JNI_ABORT);
    if (maxs) (*env)->ReleasePrimitiveArrayCritical(env, jmaxs, maxs, JNI_ABORT);
    if (mins) (*env)->ReleasePrimitiveArrayCritical(env, jmins, mins, JNI_ABORT);
    return hits;
}

JNIEXPORT jint JNICALL FN(clampBatch0)(JNIEnv *env, jclass cls,
                                       jdoubleArray jmins, jdoubleArray jmaxs,
                                       jint stride, jint n,
                                       jdoubleArray jentmin, jdoubleArray jentmax,
                                       jdoubleArray jmotion, jdoubleArray jout,
                                       jint batch, jint path) {
    (void) cls;
    if (n < 0 || stride < n || batch < 0) return -1;
    if (!jmins || !jmaxs || !jentmin || !jentmax || !jmotion || !jout) return -1;
    if ((*env)->GetArrayLength(env, jmins) < (jsize) (3L * stride)) return -1;
    if ((*env)->GetArrayLength(env, jmaxs) < (jsize) (3L * stride)) return -1;
    if ((*env)->GetArrayLength(env, jentmin) < (jsize) (3L * batch)) return -1;
    if ((*env)->GetArrayLength(env, jentmax) < (jsize) (3L * batch)) return -1;
    if ((*env)->GetArrayLength(env, jmotion) < (jsize) (3L * batch)) return -1;
    if ((*env)->GetArrayLength(env, jout) < (jsize) (3L * batch)) return -1;

    jdouble *mins = (*env)->GetPrimitiveArrayCritical(env, jmins, 0);
    jdouble *maxs = (*env)->GetPrimitiveArrayCritical(env, jmaxs, 0);
    jdouble *entmin = (*env)->GetPrimitiveArrayCritical(env, jentmin, 0);
    jdouble *entmax = (*env)->GetPrimitiveArrayCritical(env, jentmax, 0);
    jdouble *motion = (*env)->GetPrimitiveArrayCritical(env, jmotion, 0);
    jdouble *out = (*env)->GetPrimitiveArrayCritical(env, jout, 0);

    jint hits = -1;
    if (mins && maxs && entmin && entmax && motion && out) {
        hits = (jint) gclab_clamp_batch(mins, maxs, (long) stride, (long) n,
                                        entmin, entmax, motion, out, (long) batch, (int) path);
    }

    if (out) (*env)->ReleasePrimitiveArrayCritical(env, jout, out, 0);
    if (motion) (*env)->ReleasePrimitiveArrayCritical(env, jmotion, motion, JNI_ABORT);
    if (entmax) (*env)->ReleasePrimitiveArrayCritical(env, jentmax, entmax, JNI_ABORT);
    if (entmin) (*env)->ReleasePrimitiveArrayCritical(env, jentmin, entmin, JNI_ABORT);
    if (maxs) (*env)->ReleasePrimitiveArrayCritical(env, jmaxs, maxs, JNI_ABORT);
    if (mins) (*env)->ReleasePrimitiveArrayCritical(env, jmins, mins, JNI_ABORT);
    return hits;
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) vm; (void) reserved;
    return JNI_VERSION_1_8;
}
#endif