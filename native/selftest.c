/*
 * Bit-exactness self test for the gclab density kernel.
 *
 * The whole point of shipping a SIMD path is that it must not be "close enough".
 * A collision result that differs in the last bit moves an entity into a block
 * on one machine and not on another, which is a desync, not a rounding detail.
 *
 * So this test generates a pile of adversarial scenarios -- empty sets, odd
 * counts that leave a tail, NaN boxes, signed zeros, subnormals, 1e300, boxes
 * that touch exactly, motion of exactly zero -- and demands that the scalar path
 * and the widest available vector path return the *same bit pattern* for every
 * one of the three axes. memcmp on doubles, not ==, so a NaN payload mismatch
 * fails too.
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
int gclab_build_paths(void);
int gclab_runtime_paths(void);
const char *gclab_build_info(void);
int gclab_abi_version(void);

#define MAX_BOXES 40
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

static void fill_case(double *mins, double *maxs, double *entmin, double *entmax,
                      double *motion, int n, int adversarial) {
    for (int axis = 0; axis < 3; axis++) {
        for (int i = 0; i < n; i++) {
            double lo, hi;
            if (adversarial && (next_u64() % 7) == 0) {
                lo = special((int) (next_u64() % 11));
                hi = special((int) (next_u64() % 11));
            } else {
                lo = next_double() * 40.0 - 20.0;
                double w = next_double() * 2.0;
                hi = lo + w;
            }
            mins[axis * MAX_BOXES + i] = lo;
            maxs[axis * MAX_BOXES + i] = hi;
        }
    }
    for (int axis = 0; axis < 3; axis++) {
        double c;
        if (adversarial && (next_u64() % 5) == 0) {
            c = special((int) (next_u64() % 11));
        } else {
            c = next_double() * 40.0 - 20.0;
        }
        double h = (adversarial && (next_u64() % 5) == 0)
                   ? special((int) (next_u64() % 11))
                   : c + next_double() * 2.0;
        entmin[axis] = c;
        entmax[axis] = h;
        double m;
        if (adversarial && (next_u64() % 4) == 0) {
            m = special((int) (next_u64() % 11));
        } else if ((next_u64() % 6) == 0) {
            m = 0.0;
        } else {
            m = (next_double() - 0.5) * 6.0;
        }
        motion[axis] = m;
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

    double mins[CAP], maxs[CAP], entmin[3], entmax[3], motion[3];
    double ref[3], vec[3];
    long cases = 0, mismatches = 0;

    for (int iter = 0; iter < 20000; iter++) {
        int adversarial = (iter & 1);
        /* n deliberately covers 0, odd tails, and full vectors. */
        int n = (int) (next_u64() % (MAX_BOXES + 1));
        if (iter < 5) n = iter;              /* 0..4 explicitly */
        fill_case(mins, maxs, entmin, entmax, motion, n, adversarial);

        long hr = gclab_clamp_soa(mins, maxs, MAX_BOXES, n, entmin, entmax, motion, ref, PATH_SCALAR);
        long hv = gclab_clamp_soa(mins, maxs, MAX_BOXES, n, entmin, entmax, motion, vec, other);
        cases++;

        if (hr != hv) {
            if (mismatches < 5) {
                printf("hit-count mismatch n=%d scalar=%ld vector=%ld\n", n, hr, hv);
            }
            mismatches++;
            continue;
        }
        for (int a = 0; a < 3; a++) {
            if (!bits_equal(ref[a], vec[a])) {
                if (mismatches < 5) {
                    printf("bit mismatch n=%d axis=%d scalar=%.17g vector=%.17g\n",
                           n, a, ref[a], vec[a]);
                }
                mismatches++;
                break;
            }
        }
    }

    /* Explicit edge case: a box that touches the entity exactly. */
    {
        int n = 1;
        for (int i = 0; i < CAP; i++) { mins[i] = 0.0; maxs[i] = 0.0; }
        mins[0 * MAX_BOXES + 0] = 2.0; maxs[0 * MAX_BOXES + 0] = 3.0;
        mins[1 * MAX_BOXES + 0] = -1.0; maxs[1 * MAX_BOXES + 0] = 1.0;
        mins[2 * MAX_BOXES + 0] = -1.0; maxs[2 * MAX_BOXES + 0] = 1.0;
        entmin[0] = 0.0; entmax[0] = 1.0;
        entmin[1] = 0.0; entmax[1] = 1.0;
        entmin[2] = 0.0; entmax[2] = 1.0;
        motion[0] = 5.0; motion[1] = 0.0; motion[2] = 0.0;
        long hr = gclab_clamp_soa(mins, maxs, MAX_BOXES, n, entmin, entmax, motion, ref, PATH_SCALAR);
        long hv = gclab_clamp_soa(mins, maxs, MAX_BOXES, n, entmin, entmax, motion, vec, other);
        cases++;
        if (hr != hv || !bits_equal(ref[0], vec[0]) || !bits_equal(ref[0], 1.0)) {
            printf("touching-box case failed: scalar=%.17g vector=%.17g (want 1.0)\n",
                   ref[0], vec[0]);
            mismatches++;
        }
    }

    printf("cases=%ld mismatches=%ld\n", cases, mismatches);
    if (mismatches != 0) {
        printf("FAIL: the vector path is not bit-identical to the reference\n");
        return 1;
    }
    printf("OK: vector path is bit-identical on %ld adversarial cases\n", cases);
    return 0;
}