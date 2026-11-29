package dev.gclab.core;

import java.lang.management.ManagementFactory;

/**
 * Thread-local allocation accounting. This is the ground truth for every claim
 * the lab makes: bytes actually handed out by the TLAB, not wall-clock guesses.
 */
public final class Alloc {
    private static final com.sun.management.ThreadMXBean MX =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

    private Alloc() {}

    public static boolean supported() {
        try {
            MX.getCurrentThreadAllocatedBytes();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public static long bytes() {
        return MX.getCurrentThreadAllocatedBytes();
    }

    public static long since(long start) {
        return bytes() - start;
    }
}
