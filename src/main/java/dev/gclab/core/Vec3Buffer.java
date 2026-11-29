package dev.gclab.core;

/**
 * Structure-of-arrays replacement for a list of positions. Reused across frames,
 * so a steady-state frame allocates nothing here.
 */
public final class Vec3Buffer {
    private double[] x;
    private double[] y;
    private double[] z;
    private int size;

    public Vec3Buffer(int capacity) {
        int c = Math.max(4, capacity);
        x = new double[c];
        y = new double[c];
        z = new double[c];
    }

    public void clear() { size = 0; }

    public int size() { return size; }

    public void add(double px, double py, double pz) {
        if (size == x.length) grow(size + 1);
        x[size] = px;
        y[size] = py;
        z[size] = pz;
        size++;
    }

    public double getX(int i) { return x[i]; }
    public double getY(int i) { return y[i]; }
    public double getZ(int i) { return z[i]; }

    public void set(int i, double px, double py, double pz) {
        x[i] = px; y[i] = py; z[i] = pz;
    }

    private void grow(int need) {
        int cap = Math.max(need, x.length + (x.length >> 1));
        double[] nx = new double[cap];
        double[] ny = new double[cap];
        double[] nz = new double[cap];
        System.arraycopy(x, 0, nx, 0, size);
        System.arraycopy(y, 0, ny, 0, size);
        System.arraycopy(z, 0, nz, 0, size);
        x = nx; y = ny; z = nz;
    }
}
