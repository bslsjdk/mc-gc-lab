package dev.gclab.kernel;

/**
 * JNI bridge to the density kernel.
 *
 * <p>Why JNI and not the FFM API: a downcall through {@code java.lang.foreign}
 * needs {@code --enable-native-access} on Java 24+, and a mod cannot add JVM
 * arguments to somebody else's server. JNI has no such requirement and works from
 * Java 17 up, so the same jar keeps working on a plain vanilla launch.
 *
 * <p>Modes, from {@code -Dgclab.native}:
 * <ul>
 *   <li>{@code off} — never load. Java reference only.</li>
 *   <li>{@code auto} (default) — try to load; if it fails, log the exact reason
 *       once and continue on the Java reference.</li>
 *   <li>{@code require} — load or throw. This is what CI uses, so a build that
 *       silently lost its native library cannot pass as a native build.</li>
 * </ul>
 *
 * <p>The loader tries three places in order: the path in {@code -Dgclab.native.lib},
 * {@code System.loadLibrary("gclab_kernel")} (works when the library sits next to
 * the game or on {@code java.library.path}), and finally the copy extracted from
 * this jar's {@code /native/<os>-<arch>/} directory.
 */
public final class NativeKernel {

    public static final String MODE_PROPERTY = "gclab.native";
    public static final String LIB_PROPERTY = "gclab.native.lib";

    /** ABI this Java side was compiled against. The C side reports the same number. */
    public static final int EXPECTED_ABI = 6;

    public static final int PATH_SCALAR = 1;
    public static final int PATH_AVX2 = 2;
    public static final int PATH_NEON = 4;

    private static final Object LOCK = new Object();
    private static volatile boolean attempted;
    private static volatile boolean loaded;
    private static volatile String reason = "not attempted";
    private static volatile String source = "none";
    private static volatile int abi;
    private static volatile int buildPaths;
    private static volatile int runtimePaths;
    private static volatile String buildInfo = "n/a";

    private NativeKernel() {}

    public static String mode() {
        String v = System.getProperty(MODE_PROPERTY);
        if (v == null) return "auto";
        v = v.trim().toLowerCase(java.util.Locale.ROOT);
        return v.isEmpty() ? "auto" : v;
    }

    public static boolean required() { return "require".equals(mode()); }

    public static boolean disabled() { return "off".equals(mode()) || "false".equals(mode()); }

    public static boolean loaded() {
        init();
        return loaded;
    }

    /** Human readable reason the library is (not) in use. Never null. */
    public static String reason() {
        init();
        return reason;
    }

    public static String source() {
        init();
        return source;
    }

    public static int abiVersion() {
        init();
        return abi;
    }

    public static int buildPaths() {
        init();
        return buildPaths;
    }

    public static int runtimePaths() {
        init();
        return runtimePaths;
    }

    public static String buildInfo() {
        init();
        return buildInfo;
    }

    /** True when a vector path (AVX2 or NEON) is actually usable on this CPU. */
    public static boolean vectorAvailable() {
        init();
        return (runtimePaths & (PATH_AVX2 | PATH_NEON)) != 0;
    }

    public static String describe() {
        init();
        if (!loaded) return "native=unavailable (" + reason + ")";
        return "native=loaded abi=" + abi + " build=0x" + Integer.toHexString(buildPaths)
                + " runtime=0x" + Integer.toHexString(runtimePaths)
                + " info=" + buildInfo + " from=" + source;
    }

    /** Called once from the mod constructor so the log names the backend before any tick. */
    public static void report() {
        init();
        System.out.println("[gclab] " + describe());
        if (!loaded && required()) {
            System.out.println("[gclab] FATAL: -D" + MODE_PROPERTY + "=require but the kernel is not loaded");
        }
    }

    private static void init() {
        if (attempted) return;
        synchronized (LOCK) {
            if (attempted) return;
            attempted = true;
            if (disabled()) {
                reason = "disabled by -D" + MODE_PROPERTY + "=" + mode();
                return;
            }
            try {
                load();
                int a = abiVersion0();
                if (a != EXPECTED_ABI) {
                    throw new IllegalStateException("abi mismatch: java expects " + EXPECTED_ABI + ", library reports " + a);
                }
                abi = a;
                buildPaths = buildPaths0();
                runtimePaths = runtimePaths0();
                buildInfo = buildInfo0();
                loaded = true;
                reason = "ok";
            } catch (Throwable t) {
                loaded = false;
                reason = t.getClass().getSimpleName() + ": " + t.getMessage();
                if (required()) {
                    throw new IllegalStateException(
                            "gclab density kernel is required (-D" + MODE_PROPERTY + "=require) but could not be loaded: " + reason, t);
                }
            }
        }
    }

    private static void load() throws Exception {
        String explicit = System.getProperty(LIB_PROPERTY);
        if (explicit != null && !explicit.isBlank()) {
            System.load(new java.io.File(explicit.trim()).getAbsolutePath());
            source = "file:" + explicit.trim();
            return;
        }
        try {
            System.loadLibrary("gclab_kernel");
            source = "java.library.path";
            return;
        } catch (UnsatisfiedLinkError ignored) {
            // fall through to the bundled copy
        }
        String bundled = bundledResource();
        if (bundled == null) {
            throw new UnsatisfiedLinkError("no gclab_kernel on java.library.path and no bundled copy for "
                    + osName() + "-" + archName() + " (" + manifestEntry() + ")");
        }
        if (isAndroid()) {
            // Android 10+ refuses dlopen from a writable directory (W^X), and
            // java.io.tmpdir there is app-private cache -- exactly that case. The
            // jar copy therefore cannot be used on Android at all; the library has
            // to arrive through java.library.path (an APK's lib/ dir). Failing here
            // with the real reason beats an unexplained dlopen error later.
            throw new UnsatisfiedLinkError("Android refuses dlopen from a writable dir; "
                    + "put libgclab_kernel.so where java.library.path can see it instead of " + bundled);
        }
        java.io.File out = extract(bundled);
        out.setExecutable(true, false);
        try {
            System.load(out.getAbsolutePath());
        } catch (UnsatisfiedLinkError e) {
            throw new UnsatisfiedLinkError(e.getMessage() + " [extracted to " + out.getAbsolutePath() + "]");
        }
        source = "jar:" + bundled;
    }

    private static boolean isAndroid() {
        String vendor = System.getProperty("java.vendor", "").toLowerCase(java.util.Locale.ROOT);
        String vm = System.getProperty("java.vm.name", "").toLowerCase(java.util.Locale.ROOT);
        return vendor.contains("android") || vm.contains("dalvik")
                || new java.io.File("/system/build.prop").exists();
    }

    /**
     * What {@code build-native.sh} recorded for each platform, read back at runtime.
     *
     * <p>Without this, a missing platform can only be reported as "no bundled copy",
     * which does not say whether the jar was built without kernels, or that target
     * failed to compile. The manifest distinguishes the two.
     */
    private static String manifestEntry() {
        try (java.io.InputStream in = NativeKernel.class.getResourceAsStream("/native/manifest.txt")) {
            if (in == null) return "no native/manifest.txt in jar";
            String text = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String key = osName() + "-" + archName();
            for (String line : text.split("\n")) {
                if (line.startsWith(key + " ")) return "manifest: " + line.trim();
            }
            return "platform " + key + " not listed in native/manifest.txt";
        } catch (Exception e) {
            return "manifest unreadable: " + e;
        }
    }

    private static String osName() {
        String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        if (os.contains("win")) return "windows";
        if (os.contains("mac") || os.contains("darwin")) return "macos";
        return "linux";
    }

    private static String archName() {
        String a = System.getProperty("os.arch", "").toLowerCase(java.util.Locale.ROOT);
        if (a.equals("amd64") || a.equals("x86_64")) return "x86_64";
        if (a.equals("aarch64") || a.equals("arm64")) return "aarch64";
        return a;
    }

    private static String bundledResource() {
        String name = osName().equals("windows") ? "gclab_kernel.dll"
                : osName().equals("macos") ? "libgclab_kernel.dylib" : "libgclab_kernel.so";
        String path = "/native/" + osName() + "-" + archName() + "/" + name;
        return NativeKernel.class.getResource(path) == null ? null : path;
    }

    private static java.io.File extract(String resource) throws java.io.IOException {
        // Per-resource subdirectory: two gclab versions on one machine must not
        // overwrite each other's extracted library while one of them is loaded.
        java.io.File dir = new java.io.File(System.getProperty("java.io.tmpdir"),
                "gclab-native/" + Integer.toHexString(resource.hashCode()));
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new java.io.IOException("cannot create " + dir);
        }
        String base = resource.substring(resource.lastIndexOf('/') + 1);
        java.io.File out = new java.io.File(dir, base);
        try (java.io.InputStream in = NativeKernel.class.getResourceAsStream(resource)) {
            if (in == null) throw new java.io.IOException("missing resource " + resource);
            java.nio.file.Files.copy(in, out.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        out.deleteOnExit();
        return out;
    }

    // ------------------------------------------------------------- bindings

    private static native int abiVersion0();

    private static native int buildPaths0();

    private static native int runtimePaths0();

    private static native String buildInfo0();

    /**
     * How many axes went down the vector path versus the scalar one. Reported, not
     * hidden: if the vector count stays at zero on a machine that advertises AVX2 or
     * NEON, the vector code is not running and the benchmark is comparing Java with
     * C scalar code while calling it a vector win.
     */
    private static native long axesScalar0();

    private static native long axesVector0();

    /** Axes resolved by the C scalar loop since load, or -1 when not loaded. */
    public static long axesScalar() {
        init();
        return loaded ? axesScalar0() : -1L;
    }

    /** Axes resolved by the AVX2/NEON loop since load, or -1 when not loaded. */
    public static long axesVector() {
        init();
        return loaded ? axesVector0() : -1L;
    }

    /**
     * Clamps {@code motion} against {@code n} boxes laid out as three contiguous
     * arrays per bound. Returns the number of axes that were clipped, or -1.
     */
    public static native int clampSoa0(double[] mins, double[] maxs, int stride, int n,
                                       double[] entmin, double[] entmax,
                                       double[] motion, double[] out, int path);

    /**
     * Same call, but over direct buffers: no array copy, no GC pinning. The
     * caller owns the buffers and must keep them alive; capacity must cover
     * {@code 3 * stride} doubles for the box arrays and 3 doubles for the rest.
     */
    public static native int clampSoaDirect0(java.nio.ByteBuffer mins, java.nio.ByteBuffer maxs,
                                             int stride, int n,
                                             java.nio.ByteBuffer entmin, java.nio.ByteBuffer entmax,
                                             java.nio.ByteBuffer motion, java.nio.ByteBuffer out,
                                             int path);

    /**
     * Batch entry: {@code batch} entities against one box set in a single crossing.
     *
     * <p>This is the one that can actually beat the JIT. A JNI call costs about
     * 150 ns of boundary work (six array pins plus the transition); clamping 8..64
     * boxes costs 30..100 ns. Resolving one entity per call therefore loses no
     * matter how good the vector code is -- measured at 0.17x. A tick resolves
     * thousands of entities against the same neighbourhood, so one call per batch
     * divides that boundary cost by the batch size.
     */
    public static native int clampBatch0(double[] mins, double[] maxs, int stride, int n,
                                         double[] entmin, double[] entmax,
                                         double[] motion, double[] out,
                                         int batch, int path);
}