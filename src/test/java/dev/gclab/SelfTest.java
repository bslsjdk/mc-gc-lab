package dev.gclab;

import dev.gclab.core.AabbRef;
import dev.gclab.core.Alloc;
import dev.gclab.core.IntIntCounter;
import dev.gclab.core.ObjectPool;
import dev.gclab.core.OffHeapBlockIds;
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
        aabbRef();
        workloadPhases();
        workloadParity();
        workloadZeroAlloc();
        offHeap();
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

    private static void aabbRef() {
        AabbRef ref = new AabbRef().setFromCentre(1, 2, 3, 0.3, 1.8);
        Workload.Aabb box = new Workload.Aabb(1 - 0.3, 2, 3 - 0.3, 1 + 0.3, 2 + 1.8, 3 + 0.3);
        check(ref.minX() == box.minX() && ref.maxY() == box.maxY(), "aabb bounds");
        check(ref.checksum() == box.checksum(), "aabb checksum parity");
    }

    /** Every phase must agree on its own, not only in the sum. */
    private static void workloadPhases() {
        Workload w = new Workload(7);
        check(w.baselineEntity() == w.optimizedEntity(), "entity phase parity");
        check(w.baselineBlockEntity() == w.optimizedBlockEntity(), "block entity phase parity");
        check(w.baselineChunkGen() == w.optimizedChunkGen(), "chunk gen phase parity");
        check(w.baselineNetwork() == w.optimizedNetwork(), "network phase parity");
    }

    private static void workloadParity() {
        Workload w = new Workload(7);
        double a = w.baseline();
        double b = w.optimized();
        check(a == b, "workload parity " + a + " vs " + b);
    }

    /** The headline claim: steady-state optimized tick allocates nothing. */
    private static void workloadZeroAlloc() {
        Workload w = new Workload(21, 256, 4, 1024, 16, 64);
        for (int i = 0; i < 2000; i++) w.optimized();
        long start = Alloc.bytes();
        for (int i = 0; i < 200; i++) w.optimized();
        long bytes = Alloc.bytes() - start;
        check(bytes == 0, "optimized steady state allocated " + bytes + " bytes over 200 ticks");
    }

    private static void offHeap() {
        if (!OffHeapBlockIds.supported()) {
            // Explicit, not silent: the FFM bridge is unavailable on this runtime.
            System.out.println("FFM=UNSUPPORTED");
            return;
        }
        OffHeapBlockIds.requireAvailable();

        int[] data = new int[4096];
        double heapSum = 0;
        for (int i = 0; i < data.length; i++) {
            data[i] = i * 31 - 2048;
            heapSum += data[i];
        }
        try (OffHeapBlockIds table = new OffHeapBlockIds(data)) {
            check(table.length() == data.length, "ffm length");
            check(table.get(1234) == data[1234], "ffm read");
            check(table.offHeapBytes() == (long) data.length * Integer.BYTES, "ffm byte count");

            double last = 0;
            for (int i = 0; i < 2000; i++) last = table.sum();
            long start = Alloc.bytes();
            for (int i = 0; i < 200; i++) last = table.sum();
            long bytes = Alloc.bytes() - start;
            check(bytes == 0, "ffm traversal allocated " + bytes + " bytes");
            check(last == heapSum, "ffm sum parity");
        }

        Workload w = new Workload(11, 64, 2, 256, 4, 16);
        double heap = w.optimized();
        w.useOffHeapBlockIds();
        double offHeap = w.optimized();
        check(heap == offHeap, "off-heap workload parity " + heap + " vs " + offHeap);
        check(w.offHeapBytes() == 2L * 256 * Integer.BYTES, "workload off-heap bytes");
        w.close();
    }

    private SelfTest() {}
}