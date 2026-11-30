package io.lazyproto.core;

import java.util.Arrays;

/**
 * Static bitset helpers for generated messages with more than 64 fields.
 * Zero allocations once the backing {@code long[]} is allocated inside the message instance.
 */
public final class BitMaskArray {
    private BitMaskArray() {}

    public static void clearAll(long[] words) {
        Arrays.fill(words, 0L);
    }

    public static boolean get(long[] words, int bit) {
        return (words[bit >>> 6] & (1L << bit)) != 0L;
    }

    public static void set(long[] words, int bit) {
        words[bit >>> 6] |= (1L << bit);
    }

    public static void clear(long[] words, int bit) {
        words[bit >>> 6] &= ~(1L << bit);
    }

    public static boolean isZero(long[] words) {
        for (int i = 0; i < words.length; i++) {
            if (words[i] != 0L) return false;
        }
        return true;
    }

    public static boolean isAllZero(long[] a, long[] b) {
        for (int i = 0; i < a.length; i++) {
            if ((a[i] | b[i]) != 0L) return false;
        }
        return true;
    }

    public static boolean isAllZero(long[] a, long[] b, long[] c) {
        for (int i = 0; i < a.length; i++) {
            if ((a[i] | b[i] | c[i]) != 0L) return false;
        }
        return true;
    }
}
