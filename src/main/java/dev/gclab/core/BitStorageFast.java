package dev.gclab.core;

/**
 * The arithmetic of {@code SimpleBitStorage.get(int)}, with the range check lifted
 * out of the hot path.
 *
 * <p>Why this exists, in one number: the JFR CPU profile of the real server ranked
 * {@code SimpleBitStorage.get} first at 14.4% of self samples, and
 * {@code PalettedContainer.get} second at 10.4%. Together that is 28.5% of the
 * samples inside {@code ServerChunkCache.tickChunks}, which is the random-tick block
 * fetch. The method itself is six instructions of arithmetic plus one call:
 *
 * <pre>
 * Validate.inclusiveBetween(0, size - 1, index);
 * </pre>
 *
 * <p>That call is commons-lang3 doing two comparisons and building a varargs-free
 * but still non-inlined guard, once per block read, several million times per
 * measured window. It cannot be removed without changing behaviour, and behaviour
 * must not change: an out-of-range index has to keep throwing the same
 * {@link IllegalArgumentException} with the same message.
 *
 * <p>So it is not removed, it is moved: the caller checks the bound it already
 * knows, and only the out-of-range case (which vanilla would have thrown on anyway)
 * goes through the original method. The arithmetic below is a transcription of the
 * bytecode, not a re-derivation — {@code cellIndex} is the multiply-shift division
 * vanilla computes in its constructor.
 *
 * <p>Transcription is exactly the kind of thing that is wrong once and then wrong
 * forever, so it is never trusted on its own: {@link BitStorageParity} makes a
 * sample of real calls run vanilla and compare, and CI fails if a single value
 * differs. A fast path that is not compared against vanilla on live data is a guess
 * with a benchmark attached.
 */
public final class BitStorageFast {

    private BitStorageFast() {}

    /** Vanilla's {@code cellIndex}, transcribed. */
    public static int cellIndex(int index, int divideMul, int divideAdd, int divideShift) {
        long mul = Integer.toUnsignedLong(divideMul);
        long add = Integer.toUnsignedLong(divideAdd);
        return (int) (((index * mul) + add) >>> 32 >>> divideShift);
    }

    /** Vanilla's {@code get}, transcribed, without the range check. */
    public static int get(int index, long[] data, int bits, long mask, int valuesPerLong,
                          int divideMul, int divideAdd, int divideShift) {
        int cell = cellIndex(index, divideMul, divideAdd, divideShift);
        long word = data[cell];
        int offset = (index - cell * valuesPerLong) * bits;
        return (int) ((word >>> offset) & mask);
    }
}