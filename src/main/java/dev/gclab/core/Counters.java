package dev.gclab.core;

/**
 * Plain call counters for the allocation sites that matter.
 *
 * <p>The JFR profile ranks allocation <em>samples</em>, which is the right way to
 * rank bytes but a bad way to decide whether a site is cacheable: a site can
 * account for 12% of samples by being called a few times with huge shapes, or by
 * being called a million times with tiny ones, and only the second kind can be
 * memoised.
 *
 * <p>So the mixins count calls too. {@code move} is split into whole-block and
 * fractional offsets because only whole-block offsets repeat, and
 * {@code Shapes.create(AABB)} is counted because it rebuilds an
 * {@code ArrayVoxelShape} and an {@code OffsetDoubleList} for a box that may be
 * identical within a tick. The counters are plain {@code long} increments with no
 * allocation, printed once at shutdown, so they cannot pollute the numbers they
 * describe.
 */
public final class Counters {

    public static long moveWhole;
    public static long moveFractional;
    public static long shapesCreateAabb;

    private Counters() {}

    public static void report() {
        System.out.println("[gclab] calls move_whole=" + moveWhole
                + " move_fractional=" + moveFractional
                + " shapes_create_aabb=" + shapesCreateAabb);
    }
}