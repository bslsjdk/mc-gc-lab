package dev.gclab.core;

/** Primitive list. ArrayList&lt;Short&gt; boxes every element. */
public final class ShortList {
    private short[] data;
    private int size;

    public ShortList(int capacity) { data = new short[Math.max(4, capacity)]; }

    public void clear() { size = 0; }
    public int size() { return size; }
    public short get(int i) { return data[i]; }

    public void add(short v) {
        if (size == data.length) {
            short[] n = new short[data.length + (data.length >> 1)];
            System.arraycopy(data, 0, n, 0, size);
            data = n;
        }
        data[size++] = v;
    }
}
