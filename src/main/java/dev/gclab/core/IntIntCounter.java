package dev.gclab.core;

/**
 * Open-addressing int -> int counter. Replaces HashMap&lt;Integer,Integer&gt; on
 * hot paths, which allocates a box per put and per get.
 */
public final class IntIntCounter {
    private int[] keys;
    private int[] vals;
    private boolean[] used;
    private int mask;
    private int size;

    public IntIntCounter(int expected) {
        int cap = Integer.highestOneBit(Math.max(8, expected * 2) - 1) << 1;
        keys = new int[cap];
        vals = new int[cap];
        used = new boolean[cap];
        mask = cap - 1;
    }

    private static int mix(int k) {
        int h = k * 0x9E3779B9;
        return h ^ (h >>> 16);
    }

    public void add(int key, int delta) {
        int i = mix(key) & mask;
        while (used[i]) {
            if (keys[i] == key) {
                vals[i] += delta;
                return;
            }
            i = (i + 1) & mask;
        }
        used[i] = true;
        keys[i] = key;
        vals[i] = delta;
        size++;
        if (size * 4 > used.length * 3) rehash();
    }

    public int get(int key) {
        int i = mix(key) & mask;
        while (used[i]) {
            if (keys[i] == key) return vals[i];
            i = (i + 1) & mask;
        }
        return 0;
    }

    public int size() { return size; }

    /** Wipes every entry without touching the backing arrays. */
    public void clear() {
        if (size == 0) return;
        java.util.Arrays.fill(used, false);
        size = 0;
    }

    /** Stable fold over live entries, so callers can compare results. */
    public double checksum() {
        double sum = 0;
        for (int i = 0; i < used.length; i++) {
            if (used[i]) sum += keys[i] * 0.5 + vals[i];
        }
        return sum;
    }

    private void rehash() {
        int[] ok = keys, ov = vals;
        boolean[] ou = used;
        int cap = ok.length << 1;
        keys = new int[cap];
        vals = new int[cap];
        used = new boolean[cap];
        mask = cap - 1;
        size = 0;
        for (int j = 0; j < ok.length; j++) {
            if (ou[j]) add(ok[j], ov[j]);
        }
    }
}
