/*
 * gclab density kernel -- motion clamping over a structure-of-arrays box set.
 *
 * WHY THIS EXISTS
 * ---------------
 * Collision resolution is the densest arithmetic in a server tick: every moving
 * entity asks "how far can I go on each axis before a box stops me", thousands of
 * times per tick, over a list of boxes. In Java that walk is a pointer chase over
 * AABB objects with a branch per box per axis, and every intermediate value is
 * reloaded from the heap.
 *
 * This kernel asks the same question in the shape the FPU wants: boxes split into
 * six contiguous double arrays (SoA), so one AVX2 load covers four boxes and one
 * NEON load covers two, the per-box branch becomes compare+mask+min/max, and
 * nothing is allocated at all.
 *
 * WHY JNI AND NOT FFM
 * -------------------
 * FFM downcalls need --enable-native-access on Java 24+, which a mod cannot add
 * to somebody else's JVM. JNI has no such requirement, works on Java 17+, and
 * costs one call per batch instead of one per box. The jar therefore ships a
 * plain JNI library per platform and loads it with System.load.
 *
 * CONTRACT (identical in Java reference, scalar C, AVX2 and NEON)
 * --------------------------------------------------------------
 *   mins[axis*stride + i], maxs[axis*stride + i]   box i on that axis
 *   entmin[3], entmax[3], motion[3], out[3]
 *   returns the number of axes whose motion was clipped, or -1 on bad input
 *
 *   for axis a, with o1=(a+1)%3, o2=(a+2)%3:
 *     mv = motion[a]
 *     for each box i that strictly overlaps on o1 and o2:
 *       if mv > 0: cand = mins[a][i] - entmax[a]; keep if cand >= -EPS and cand < mv
 *       if mv < 0: cand = maxs[a][i] - entmin[a]; keep if cand <= +EPS and cand > mv
 *     out[a] = mv (running min for positive, running max for negative)
 *
 * The vector paths compute min/max over all valid candidates at once and merge
 * with the incoming motion afterwards. Running min/max and batch min/max are the
 * same function, so the result is bit identical, not merely close: everything is
 * add/sub/compare/min/max with -ffp-contract=off, so no FMA contraction and no
 * reassociation can move a bit. That property is what makes it safe to ship a
 * native fast path, and both the C self-test and the JVM harness enforce it on
 * NaN, signed zero, subnormals and huge magnitudes.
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

#define GCLAB_ABI 3
#define GCLAB_EPS 1.0e-7

#define PATH_SCALAR 1
#define PATH_AVX2 2
#define PATH_NEON 4

#define BIG_POS 1.0e300
#define BIG_NEG (-1.0e300)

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
static int gclab_have_avx2(void) {
    __builtin_cpu_init();
    return __builtin_cpu_supports("avx2") ? 1 : 0;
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

    if (mv > 0.0) {
        for (long i = 0; i < n; i++) {
            if (!(lo1 < mx_1[i] && hi1 > mn_1[i])) continue;
            if (!(lo2 < mx_2[i] && hi2 > mn_2[i])) continue;
            double cand = mn_a[i] - emax_a;
            if (cand >= -GCLAB_EPS && cand < mv) mv = cand;
        }
    } else if (mv < 0.0) {
        for (long i = 0; i < n; i++) {
            if (!(lo1 < mx_1[i] && hi1 > mn_1[i])) continue;
            if (!(lo2 < mx_2[i] && hi2 > mn_2[i])) continue;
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

    if (!(mv > 0.0) && !(mv < 0.0)) return mv;

    const __m256d lo1 = _mm256_set1_pd(entmin[o1]);
    const __m256d hi1 = _mm256_set1_pd(entmax[o1]);
    const __m256d lo2 = _mm256_set1_pd(entmin[o2]);
    const __m256d hi2 = _mm256_set1_pd(entmax[o2]);
    const __m256d emax_a_v = _mm256_set1_pd(emax_a);
    const __m256d emin_a_v = _mm256_set1_pd(emin_a);
    const __m256d neg_eps = _mm256_set1_pd(-GCLAB_EPS);
    const __m256d pos_eps = _mm256_set1_pd(GCLAB_EPS);
    const __m256d big_pos = _mm256_set1_pd(BIG_POS);
    const __m256d big_neg = _mm256_set1_pd(BIG_NEG);

    __m256d best_pos = big_pos;
    __m256d best_neg = big_neg;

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

        best_pos = _mm256_min_pd(best_pos, _mm256_blendv_pd(big_pos, cpos, pv));
        best_neg = _mm256_max_pd(best_neg, _mm256_blendv_pd(big_neg, cneg, nv));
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
    const float64x2_t big_pos = vdupq_n_f64(BIG_POS);
    const float64x2_t big_neg = vdupq_n_f64(BIG_NEG);

    double pos = BIG_POS, neg = BIG_NEG;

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

        float64x2_t p = vbslq_f64(vandq_u64(ok, vcgeq_f64(cpos, neg_eps)), cpos, big_pos);
        float64x2_t q = vbslq_f64(vandq_u64(ok, vcleq_f64(cneg, pos_eps)), cneg, big_neg);

        double pt[2], qt[2];
        vst1q_f64(pt, p);
        vst1q_f64(qt, q);
        if (pt[0] < pos) pos = pt[0];
        if (pt[1] < pos) pos = pt[1];
        if (qt[0] > neg) neg = qt[0];
        if (qt[1] > neg) neg = qt[1];
    }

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
        double mv = clamp_axis(mins, maxs, stride, n, a, entmin, entmax, motion[a], path);
        out[a] = mv;
        if (mv != motion[a]) hits++;
    }
    return hits;
}

/* ---------------------------------------------------------------- JNI */

#ifdef GCLAB_JNI
#define FN(name) Java_dev_gclab_native_NativeCollide_##name

JNIEXPORT jint JNICALL FN(abiVersion)(JNIEnv *env, jclass cls) {
    (void) env; (void) cls;
    return (jint) GCLAB_ABI;
}

JNIEXPORT jint JNICALL FN(buildPaths)(JNIEnv *env, jclass cls) {
    (void) env; (void) cls;
    return (jint) gclab_build_paths();
}

JNIEXPORT jint JNICALL FN(runtimePaths)(JNIEnv *env, jclass cls) {
    (void) env; (void) cls;
    return (jint) gclab_runtime_paths();
}

JNIEXPORT jstring JNICALL FN(buildInfo)(JNIEnv *env, jclass cls) {
    (void) cls;
    return (*env)->NewStringUTF(env, gclab_build_info());
}

JNIEXPORT jint JNICALL FN(clampSoa)(JNIEnv *env, jclass cls,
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

/*
 * Zero-copy entry: the Java side owns direct ByteBuffers, so this path does not
 * copy anything and does not pin the heap. One JNI call per batch of boxes.
 */
JNIEXPORT jint JNICALL FN(clampSoaDirect)(JNIEnv *env, jclass cls,
                                          jobject jmins, jobject jmaxs,
                                          jint stride, jint n,
                                          jobject jentmin, jobject jentmax,
                                          jobject jmotion, jobject jout,
                                          jint path) {
    (void) cls;
    if (n < 0 || stride < n) return -1;
    if (!jmins || !jmaxs || !jentmin || !jentmax || !jmotion || !jout) return -1;

    double *mins = (double *) (*env)->GetDirectBufferAddress(env, jmins);
    double *maxs = (double *) (*env)->GetDirectBufferAddress(env, jmaxs);
    double *entmin = (double *) (*env)->GetDirectBufferAddress(env, jentmin);
    double *entmax = (double *) (*env)->GetDirectBufferAddress(env, jentmax);
    double *motion = (double *) (*env)->GetDirectBufferAddress(env, jmotion);
    double *out = (double *) (*env)->GetDirectBufferAddress(env, jout);
    if (!mins || !maxs || !entmin || !entmax || !motion || !out) return -1;

    if ((*env)->GetDirectBufferCapacity(env, jmins) < (jlong) (3L * stride * 8L)) return -1;
    if ((*env)->GetDirectBufferCapacity(env, jmaxs) < (jlong) (3L * stride * 8L)) return -1;

    return (jint) gclab_clamp_soa(mins, maxs, (long) stride, (long) n,
                                  entmin, entmax, motion, out, (int) path);
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) vm; (void) reserved;
    return JNI_VERSION_1_8;
}
#endif