#!/usr/bin/env bash
#
# Builds the density kernel for every platform the jar claims to support, and
# runs the C-level bit-exactness self test on the host.
#
# Design rules, because this is the part that usually rots:
#
#   1. The host build must produce a self test that PASSES before any library is
#      accepted. A kernel that is not bit-identical to the scalar reference is
#      not shipped, no matter how fast it is.
#   2. Every target is attempted. A target that fails is reported by name with the
#      compiler output, and written to the manifest as unavailable. The Java side
#      then logs that exact fact at startup instead of pretending.
#   3. linux-x86_64 and linux-aarch64 are REQUIRED: without them the mod would
#      claim native support on the two platforms the CI actually tests. Their
#      failure fails this script.
#   4. -ffp-contract=off everywhere. FMA contraction would change results.
#
# Usage: scripts/build-native.sh <outdir> [--require-all]
#
set -uo pipefail

OUT="${1:-build/native}"
REQUIRE_ALL=0
[ "${2:-}" = "--require-all" ] && REQUIRE_ALL=1

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SRC="$ROOT/native/gclab_collide.c"
TEST="$ROOT/native/selftest.c"
mkdir -p "$OUT"

CFLAGS="-O2 -fPIC -fno-strict-aliasing -ffp-contract=off -fno-math-errno -Wall -Wextra -Wno-unused-parameter"

fail=0
note() { printf '[native] %s\n' "$*"; }

# ------------------------------------------------------------------ headers
JDK_INC=""
for cand in "${JAVA_HOME:-}" "$(dirname "$(dirname "$(command -v javac 2>/dev/null || echo /nonexistent)")")"; do
    [ -n "$cand" ] && [ -f "$cand/include/jni.h" ] && JDK_INC="$cand/include" && break
done
if [ -z "$JDK_INC" ]; then
    for cand in /usr/lib/jvm/*/include /opt/java/openjdk/include; do
        [ -f "$cand/jni.h" ] && JDK_INC="$cand" && break
    done
fi
if [ -z "$JDK_INC" ]; then
    note "FATAL: no JDK headers (jni.h) found; set JAVA_HOME"
    exit 1
fi
note "jni headers: $JDK_INC"

# ------------------------------------------------------- host self test (gcc)
HOST_CC="$(command -v cc || command -v gcc || command -v clang || true)"
if [ -z "$HOST_CC" ]; then
    note "FATAL: no host C compiler"
    exit 1
fi

note "building self test with $HOST_CC"
if ! "$HOST_CC" $CFLAGS -o "$OUT/selftest" "$TEST" "$SRC"; then
    note "FATAL: self test does not compile"
    exit 1
fi
if ! "$OUT/selftest"; then
    note "FATAL: self test failed -- the vector path is not bit-identical"
    exit 1
fi
note "self test passed"

# --------------------------------------------------------------- zig targets
# zig cc is a clang that ships libc headers for every target, so one toolchain
# builds linux, windows and macOS without a cross sysroot on the runner.
ZIG=""
if command -v zig >/dev/null 2>&1; then
    ZIG="$(command -v zig)"
elif [ -x "$ROOT/.tools/zig" ]; then
    ZIG="$ROOT/.tools/zig"
fi

declare -A TARGETS=(
    ["linux-x86_64"]="x86_64-linux-gnu|libgclab_kernel.so|so|linux"
    ["linux-aarch64"]="aarch64-linux-gnu|libgclab_kernel.so|so|linux"
    ["windows-x86_64"]="x86_64-windows-gnu|gclab_kernel.dll|dll|win32"
    ["macos-x86_64"]="x86_64-macos|libgclab_kernel.dylib|dylib|darwin"
    ["macos-aarch64"]="aarch64-macos|libgclab_kernel.dylib|dylib|darwin"
)

# The JDK ships jni.h plus exactly one platform's jni_md.h, so cross-compiling to
# Windows or macOS dies on a missing jni_md.h. These shims are the whole of what
# jni_md.h has to provide, written out per target instead of borrowing the host's.
write_jni_md() {
    local dir="$1" family="$2"
    mkdir -p "$dir"
    case "$family" in
        win32)
            cat > "$dir/jni_md.h" <<'HDR'
#ifndef _JAVASOFT_JNI_MD_H_
#define _JAVASOFT_JNI_MD_H_
/* Guarded on purpose: jni.h defines JNICALL too, and on Win64 __stdcall is a
 * no-op, so whoever wins the race does not change codegen. Unguarded, the
 * compiler emits a macro-redefined warning on every Windows build and the
 * warning is what hides the next real one. */
#ifndef JNIEXPORT
#define JNIEXPORT __declspec(dllexport)
#endif
#ifndef JNIIMPORT
#define JNIIMPORT __declspec(dllimport)
#endif
#ifndef JNICALL
#define JNICALL __stdcall
#endif
typedef long jint;
typedef __int64 jlong;
typedef signed char jbyte;
#endif
HDR
            ;;
        *)
            cat > "$dir/jni_md.h" <<'HDR'
#ifndef _JAVASOFT_JNI_MD_H_
#define _JAVASOFT_JNI_MD_H_
#ifndef JNIEXPORT
#define JNIEXPORT __attribute__((visibility("default")))
#endif
#ifndef JNIIMPORT
#define JNIIMPORT
#endif
#ifndef JNICALL
#define JNICALL
#endif
typedef int jint;
#ifdef _LP64
typedef long jlong;
#else
typedef long long jlong;
#endif
typedef signed char jbyte;
#endif
HDR
            ;;
    esac
}

manifest="$OUT/manifest.txt"
: > "$manifest"

for name in "${!TARGETS[@]}"; do
    IFS='|' read -r triple libname ext jnidir <<< "${TARGETS[$name]}"
    mkdir -p "$OUT/$name"
    dest="$OUT/$name/$libname"
    shim="$OUT/$name/.jni"
    write_jni_md "$shim" "$jnidir"
    # jni.h itself has to live next to the shim: it includes "jni_md.h" with
    # quotes, so the compiler looks in jni.h's own directory first. Copying jni.h
    # into the shim directory is what makes the shim win over the host's header.
    cp "$JDK_INC/jni.h" "$shim/jni.h"

    if [ -z "$ZIG" ]; then
        note "$name: skipped (no zig toolchain)"
        echo "$name unavailable no-zig" >> "$manifest"
        [ "$REQUIRE_ALL" = "1" ] && fail=1
        continue
    fi

    extra=""
    case "$ext" in
        dylib) extra="-dynamiclib -Wl,-install_name,@rpath/$libname" ;;
        so)    extra="-shared" ;;
        dll)   extra="-shared" ;;
    esac

    log="$OUT/$name/build.log"
    if "$ZIG" cc -target "$triple" $CFLAGS $extra \
            -DGCLAB_JNI \
            -I"$shim" -I"$JDK_INC" -I"$JDK_INC/$jnidir" \
            -o "$dest" "$SRC" >"$log" 2>&1; then
        size=$(wc -c < "$dest" | tr -d ' ')
        note "$name: ok ($size bytes)"
        echo "$name ok $size" >> "$manifest"
    else
        note "$name: FAILED"
        tail -20 "$log" | sed 's/^/[native]   /'
        echo "$name failed" >> "$manifest"
        case "$name" in
            linux-x86_64|linux-aarch64) fail=1 ;;
            *) [ "$REQUIRE_ALL" = "1" ] && fail=1 ;;
        esac
    fi
done

note "manifest:"
sed 's/^/[native]   /' "$manifest"

if [ "$fail" != "0" ]; then
    note "FATAL: a required target did not build"
    exit 1
fi
note "done"