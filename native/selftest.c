/*
 * Bit-exactness self test for the gclab density kernel.
 *
 * The whole point of shipping a SIMD path is that it must not be "close enough".
 * A collision result that differs in the last bit moves an entity into a block on
 * one machine and not on another, which is a desync, not a rounding detail.
 *
 * So this test generates adversarial scenarios -- empty sets, odd counts that
 * leave a tail, NaN boxes, signed zeros, subnormals, infinities, 1e300, boxes that
 * touch exactly, motion of exactly zero, and entities already embedded inside a
 * shape (which is what triggers the direction-flip fallback) -- and demands that
 * the scalar path and the widest available vector path return the *same bit
 * pattern* for every axis. memcmp on doubles, not ==, so a NaN payload mismatch
 * fails too.
 *
 * Both entry points are checked: single-entity and batch. The batch one is the
 * shape the game would actually call, and it is the one that found the zero-sign
 * and direction-flip problems in the first place.
 *
 * Build (x86_64, aarch64 and any other target):
 *   cc -O2 -ffp-contract=off -o selftest selftest.c gclab_collide.c
 * Run:
 *   ./selftest
 *
 * Exit code 0 means every case agreed. Anything else is a hard failure.
 */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>

#define PATH_SCALAR 1
#define PATH_AVX2 2
#define PATH_NEON 4

long gclab_clamp_soa(const double *mins, const double *maxs, long stride, long n,
                     const double *entmin, const double *entmax,
                     const double *motion, double *out, int path);
long gclab_clamp_batch(const double *mins, const double *maxs, long stride, long n,
                       const double *entmin, const double *entmax,
                       const double *motion, double *out, long batch, int path);
int gclab_build_paths(void);
int gclab_runtime_paths(void);
const char *gclab_build_info(void);
int gclab_abi_version(void);

#define MAX_BOXES 64
#define STRIDE MAX_BOXES
#define MAX_BATCH 64
#define CAP (3 * MAX_BOXES)

static unsigned long long rng_state = 0x2545F4914F6CDD1DULL;

static unsigned long long next_u64(void) {
    rng_state ^= rng_state << 13;
    rng_state ^= rng_state >> 7;
    rng_state ^= rng_state << 17;
    return rng_state;
}

static double next_double(void) {
    return (double) (next_u64() >> 11) * (1.0 / 9007199254740992.0);
}

/* Values chosen to break a naive implementation. */
static double special(int pick) {
    switch (pick) {
        case 0: return 0.0;
        case 1: return -0.0;
        case 2: return NAN;
        case 3: return INFINITY;
        case 4: return -INFINITY;
        case 5: return 1.0e300;
        case 6: return -1.0e300;
        case 7: return 4.9e-324;       /* smallest subnormal */
        case 8: return 1.0e-7;         /* exactly the epsilon */
        case 9: return -1.0e-7;
        default: return next_double() * 2000.0 - 1000.0;
    }
}

static int bits_equal(double a, double b) {
    return memcmp(&a, &b, sizeof(double)) == 0;
}

static void fill_boxes(double *mins, double *maxs, int n, int adversarial) {
    for (int axis = 0; axis < 3; axis++) {
        for (int i = 0; i < STRIDE; i++) {
            mins[axis * STRIDE + i] = 0.0;
            maxs[axis * STRIDE + i] = 0.0;
        }
        for (int i = 0; i < n; i++) {
            double lo, hi;
            if (adversarial && (next_u64() % 6) == 0) {
                lo = special((int) (next_u64() % 11));
                hi = special((int) (next_u64() % 11));
            } else {
                lo = next_double() * 40.0 - 20.0;
                hi = lo + next_double() * 2.0;
            }
            mins[axis * STRIDE + i] = lo;
            maxs[axis * STRIDE + i] = hi;
        }
    }
}

static void fill_entity(double *entmin, double *entmax, double *motion, int base, int adversarial) {
    for (int axis = 0; axis < 3; axis++) {
        double c, h;
        if (adversarial && (next_u64() % 4) == 0) {
            c = special((int) (next_u64() % 11));
            h = special((int) (next_u64() % 11));
        } else if (adversarial && (next_u64() % 3) == 0) {
            /* Embedded case: a tiny box sitting on a face, which is what makes a
               candidate land on the far side of zero and flip the direction. */
            c = -1.0e-8 + next_double() * 2.0e-8;
            h = c + next_double() * 2.0e-8;
        } else {
            c = next_double() * 40.0 - 20.0;
            h = c + next_double() * 2.0;
        }
        entmin[base + axis] = c;
        entmax[base + axis] = h;

        double m;
        if (adversarial && (next_u64() % 4) == 0) m = special((int) (next_u64() % 11));
        else if ((next_u64() % 6) == 0) m = 0.0;
        else m = (next_double() - 0.5) * 6.0;
        motion[base + axis] = m;
    }
}

int main(void) {
    int build = gclab_build_paths();
    int runtime = gclab_runtime_paths();
    printf("abi=%d build=0x%x runtime=0x%x info=%s\n",
           gclab_abi_version(), build, runtime, gclab_build_info());

    int other = (runtime & PATH_AVX2) ? PATH_AVX2 : ((runtime & PATH_NEON) ? PATH_NEON : PATH_SCALAR);
    if (other == PATH_SCALAR) {
        printf("no vector path available on this cpu: the test would be trivial\n");
        return 2;
    }
    printf("comparing scalar vs path 0x%x\n", other);

    double mins[CAP], maxs[CAP];
    double entmin[3 * MAX_BATCH], entmax[3 * MAX_BATCH], motion[3 * MAX_BATCH];
    double ref[3 * MAX_BATCH], vec[3 * MAX_BATCH];
    long cases = 0, mismatches = 0;

    for (int iter = 0; iter < 40000; iter++) {
        int adversarial = (iter & 1);
        int n = (int) (next_u64() % (MAX_BOXES + 1));
        if (iter < 6) n = iter;              /* 0..5 explicitly, covers empty and tails */
        fill_boxes(mins, maxs, n, adversarial);

        int batch = 1 + (int) (next_u64() % MAX_BATCH);
        for (int b = 0; b < batch; b++) fill_entity(entmin, entmax, motion, b * 3, adversarial);

        /* ---- batch entry point */
        long hr = gclab_clamp_batch(mins, maxs, STRIDE, n, entmin, entmax, motion, ref, batch, PATH_SCALAR);
        long hv = gclab_clamp_batch(mins, maxs, STRIDE, n, entmin, entmax, motion, vec, batch, other);
        cases++;
        if (hr != hv) {
            if (mismatches < 5) printf("batch hit mismatch n=%d batch=%d scalar=%ld vector=%ld\n", n, batch, hr, hv);
            mismatches++;
            continue;
        }
        for (int i = 0; i < batch * 3; i++) {
            if (!bits_equal(ref[i], vec[i])) {
                if (mismatches < 5) {
                    printf("batch bit mismatch n=%d index=%d scalar=%.17g vector=%.17g\n",
                           n, i, ref[i], vec[i]);
                }
                mismatches++;
                break;
            }
        }

        /* ---- single entry point */
        if ((iter & 3) == 0) {
            long sr = gclab_clamp_soa(mins, maxs, STRIDE, n, entmin, entmax, motion, ref, PATH_SCALAR);
            long sv = gclab_clamp_soa(mins, maxs, STRIDE, n, entmin, entmax, motion, vec, other);
            cases++;
            if (sr != sv) {
                if (mismatches < 5) printf("single hit mismatch n=%d scalar=%ld vector=%ld\n", n, sr, sv);
                mismatches++;
                continue;
            }
            for (int a = 0; a < 3; a++) {
                if (!bits_equal(ref[a], vec[a])) {
                    if (mismatches < 5) {
                        printf("single bit mismatch n=%d axis=%d scalar=%.17g vector=%.17g\n",
                               n, a, ref[a], vec[a]);
                    }
                    mismatches++;
                    break;
                }
            }
        }
    }

    /* Explicit edge cases the random generator is unlikely to hit exactly. */
    {
        int fails = 0;

        /* 1. A box that touches the entity exactly: motion must clip to 1.0. */
        memset(mins, 0, sizeof(mins));
        memset(maxs, 0, sizeof(maxs));
        mins[0 * STRIDE + 0] = 2.0; maxs[0 * STRIDE + 0] = 3.0;
        mins[1 * STRIDE + 0] = -1.0; maxs[1 * STRIDE + 0] = 1.0;
        mins[2 * STRIDE + 0] = -1.0; maxs[2 * STRIDE + 0] = 1.0;
        entmin[0] = 0; entmin[1] = 0; entmin[2] = 0;
        entmax[0] = 1; entmax[1] = 1; entmax[2] = 1;
        motion[0] = 5; motion[1] = 0; motion[2] = 0;
        gclab_clamp_soa(mins, maxs, STRIDE, 1, entmin, entmax, motion, ref, PATH_SCALAR);
        gclab_clamp_soa(mins, maxs, STRIDE, 1, entmin, entmax, motion, vec, other);
        cases++;
        if (ref[0] != 1.0 || !bits_equal(ref[0], vec[0])) {
            printf("touching box failed: scalar=%.17g vector=%.17g (want 1.0)\n", ref[0], vec[0]);
            fails++;
        }

        /* 2. Zero sign: a clip that lands on zero must report +0.0 from both paths. */
        memset(mins, 0, sizeof(mins));
        memset(maxs, 0, sizeof(maxs));
        mins[0 * STRIDE + 0] = 0.0; maxs[0 * STRIDE + 0] = 1.0;
        mins[1 * STRIDE + 0] = -1.0; maxs[1 * STRIDE + 0] = 1.0;
        mins[2 * STRIDE + 0] = -1.0; maxs[2 * STRIDE + 0] = 1.0;
        entmin[0] = -1; entmin[1] = 0; entmin[2] = 0;
        entmax[0] = 0; entmax[1] = 1; entmax[2] = 1;
        motion[0] = 3; motion[1] = 0; motion[2] = 0;
        gclab_clamp_soa(mins, maxs, STRIDE, 1, entmin, entmax, motion, ref, PATH_SCALAR);
        gclab_clamp_soa(mins, maxs, STRIDE, 1, entmin, entmax, motion, vec, other);
        cases++;
        if (!bits_equal(ref[0], 0.0) || !bits_equal(vec[0], 0.0)) {
            printf("zero sign failed: scalar=%.17g vector=%.17g (want +0.0)\n", ref[0], vec[0]);
            fails++;
        }

        /* 3. Direction flip: box A clips slightly past zero, box B is further away.
           The reference flips direction after A, so B must be evaluated negatively. */
        memset(mins, 0, sizeof(mins));
        memset(maxs, 0, sizeof(maxs));
        mins[0 * STRIDE + 0] = -1.0e-8; maxs[0 * STRIDE + 0] = 0.5;
        mins[1 * STRIDE + 0] = -1.0;    maxs[1 * STRIDE + 0] = 1.0;
        mins[2 * STRIDE + 0] = -1.0;    maxs[2 * STRIDE + 0] = 1.0;
        mins[0 * STRIDE + 1] = -0.9;    maxs[0 * STRIDE + 1] = -0.5;
        mins[1 * STRIDE + 1] = -1.0;    maxs[1 * STRIDE + 1] = 1.0;
        mins[2 * STRIDE + 1] = -1.0;    maxs[2 * STRIDE + 1] = 1.0;
        entmin[0] = 0; entmin[1] = 0; entmin[2] = 0;
        entmax[0] = 0; entmax[1] = 1; entmax[2] = 1;
        motion[0] = 1.0; motion[1] = 0; motion[2] = 0;
        gclab_clamp_soa(mins, maxs, STRIDE, 2, entmin, entmax, motion, ref, PATH_SCALAR);
        gclab_clamp_soa(mins, maxs, STRIDE, 2, entmin, entmax, motion, vec, other);
        cases++;
        if (!bits_equal(ref[0], vec[0])) {
            printf("direction flip failed: scalar=%.17g vector=%.17g\n", ref[0], vec[0]);
            fails++;
        } else {
            printf("direction flip case: both paths give %.17g\n", ref[0]);
        }

        /* 4. Infinite motion against nothing: must stay infinite, not 1e300. */
        memset(mins, 0, sizeof(mins));
        memset(maxs, 0, sizeof(maxs));
        entmin[0] = 0; entmin[1] = 0; entmin[2] = 0;
        entmax[0] = 1; entmax[1] = 1; entmax[2] = 1;
        motion[0] = INFINITY; motion[1] = -INFINITY; motion[2] = 0;
        gclab_clamp_soa(mins, maxs, STRIDE, 0, entmin, entmax, motion, ref, PATH_SCALAR);
        gclab_clamp_soa(mins, maxs, STRIDE, 0, entmin, entmax, motion, vec, other);
        cases++;
        if (!isinf(ref[0]) || !bits_equal(ref[0], vec[0]) || !isinf(vec[1])) {
            printf("infinite motion failed: scalar=%.17g/%.17g vector=%.17g/%.17g\n",
                   ref[0], ref[1], vec[0], vec[1]);
            fails++;
        }

        mismatches += fails;
        if (fails == 0) printf("explicit edge cases ok: touch, zero sign, direction flip, infinity\n");
    }

    printf("cases=%ld mismatches=%ld\n", cases, mismatches);
    if (mismatches != 0) {
        printf("FAIL: the vector path is not bit-identical to the reference\n");
        return 1;
    }
    printf("OK: vector path is bit-identical on %ld adversarial cases\n", cases);
    return 0;
}