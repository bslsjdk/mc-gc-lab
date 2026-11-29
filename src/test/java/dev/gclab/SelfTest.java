package dev.gclab;

import dev.gclab.core.IntIntCounter;
import dev.gclab.core.ObjectPool;
import dev.gclab.core.ShortList;
import dev.gclab.core.Vec3Buffer;
import dev.gclab.core.Workload;

/** Plain assertions, no test framework, so it runs on a bare JDK. */
public final class SelfTest {

    public static void main(String[] args) {
        vec3Buffer();
        counter();
        shortList();
        pool();
        workloadParity();
        System.out.println("SELFTEST=PASS");
    }

    private static void check(boolean cond, String what) {
        if (!cond) throw new AssertionError("failed: " + what);
    }

    private static void vec3Buffer() {
        Vec3Buffer b = new Vec3Buffer(2);
        for (int i = 0; i < 100; i++) b.add(i, i * 2, i * 3);
        check(b.size() == 100, "buffer size");
        check(b.getX(99) == 99 && b.getY(99) == 198 && b.getZ(99) == 297, "buffer values");
        b.clear();
        check(b.size() == 0, "buffer clear");
    }

    private static void counter() {
        IntIntCounter c = new IntIntCounter(8);
        for (int i = 0; i < 1000; i++) c.add(i % 64, 1);
        check(c.get(0) == 16, "counter bucket 0");
        check(c.size() == 64, "counter distinct");
        double sum = c.checksum();
        check(sum > 0, "counter checksum");
        c.clear();
        check(c.size() == 0 && c.get(0) == 0, "counter clear");
    }

    private static void shortList() {
        ShortList l = new ShortList(1);
        for (short s = 0; s < 500; s++) l.add(s);
        check(l.size() == 500 && l.get(499) == 499, "short list");
        l.clear();
        check(l.size() == 0, "short list clear");
    }

    private static void pool() {
        ObjectPool<int[]> p = new ObjectPool<>(4, () -> new int[8]);
        check(p.freeCount() == 4, "pool prefilled");
        int[] a = p.borrow();
        check(p.freeCount() == 3, "pool hands out");
        p.release(a);
        check(p.freeCount() == 4, "pool takes back");
        p.release(new int[8]);
        check(p.freeCount() == 4, "pool cap respected");
    }

    private static void workloadParity() {
        Workload w = new Workload(7);
        double a = w.baseline();
        double b = w.optimized();
        check(Math.abs(a - b) < 1e-6, "workload parity " + a + " vs " + b);
    }

    private SelfTest() {}
}
