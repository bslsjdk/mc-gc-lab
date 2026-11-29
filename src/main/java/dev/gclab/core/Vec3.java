package dev.gclab.core;

/** Baseline: one object per position. This is what vanilla-style code does. */
public record Vec3(double x, double y, double z) {
    public Vec3 add(Vec3 o) { return new Vec3(x + o.x, y + o.y, z + o.z); }
    public Vec3 scale(double s) { return new Vec3(x * s, y * s, z * s); }
}
