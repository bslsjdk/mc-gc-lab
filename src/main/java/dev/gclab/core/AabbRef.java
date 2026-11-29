package dev.gclab.core;

/**
 * Mutable, reusable replacement for a per-tick {@code new Aabb(...)}. Vanilla
 * style collision code allocates one bounding box per entity per tick; reusing a
 * single instance keeps the values in registers and hands the GC nothing.
 *
 * <p>The {@link #checksum()} fold is the exact same expression the baseline
 * {@link Workload.Aabb} record uses, so parity is bit-identical.
 */
public final class AabbRef {
    private double minX;
    private double minY;
    private double minZ;
    private double maxX;
    private double maxY;
    private double maxZ;

    public AabbRef set(double minX, double minY, double minZ,
                       double maxX, double maxY, double maxZ) {
        this.minX = minX;
        this.minY = minY;
        this.minZ = minZ;
        this.maxX = maxX;
        this.maxY = maxY;
        this.maxZ = maxZ;
        return this;
    }

    /** Sets a box from an entity centre, half-width and height. */
    public AabbRef setFromCentre(double x, double y, double z, double halfWidth, double height) {
        return set(x - halfWidth, y, z - halfWidth, x + halfWidth, y + height, z + halfWidth);
    }

    public double minX() { return minX; }
    public double minY() { return minY; }
    public double minZ() { return minZ; }
    public double maxX() { return maxX; }
    public double maxY() { return maxY; }
    public double maxZ() { return maxZ; }

    /** Exactness-preserving fold: every weight is a binary fraction. */
    public double checksum() {
        return minX * 0.25 + minY * 0.125 + minZ * 0.0625
                + maxX * 0.03125 + maxY * 0.015625 + maxZ * 0.0078125;
    }
}