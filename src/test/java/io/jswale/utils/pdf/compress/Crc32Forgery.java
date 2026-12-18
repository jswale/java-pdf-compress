package io.jswale.utils.pdf.compress;

import java.util.Arrays;
import java.util.zip.CRC32;

/** Builds data with a chosen CRC32, as an attacker would: CRC32 is linear, so 4 free bytes reach any value. */
public final class Crc32Forgery {

    private Crc32Forgery() {
    }

    public static long crc32(final byte[] bytes) {
        final var crc = new CRC32();
        crc.update(bytes);
        return crc.getValue();
    }

    /** {@code prefix} followed by 4 bytes such that the result has the CRC32 {@code target}. */
    public static byte[] forge(final byte[] prefix, final long target) {
        final var base = withSuffix(prefix, 0);
        // The CRC of prefix + x is base XOR L(x), L linear: solve L(x) = target XOR base bit by bit.
        final var rows = new long[32];
        final var combos = new long[32];
        for (var i = 0; i < 32; i++) {
            rows[i] = withSuffix(prefix, 1L << i) ^ base;
            combos[i] = 1L << i;
        }
        var remaining = target ^ base;
        var solution = 0L;
        for (var bit = 31; bit >= 0; bit--) {
            var pivot = -1;
            for (var r = 0; r < 32 && pivot < 0; r++) {
                if (rows[r] >> bit == 1) {
                    pivot = r;
                }
            }
            if (pivot < 0) {
                continue;
            }
            for (var r = 0; r < 32; r++) {
                if (r != pivot && (rows[r] >> bit & 1) == 1) {
                    rows[r] ^= rows[pivot];
                    combos[r] ^= combos[pivot];
                }
            }
            if ((remaining >> bit & 1) == 1) {
                remaining ^= rows[pivot];
                solution ^= combos[pivot];
            }
            rows[pivot] = 0;
        }
        final var result = Arrays.copyOf(prefix, prefix.length + 4);
        for (var i = 0; i < 4; i++) {
            result[prefix.length + i] = (byte) (solution >> (8 * i));
        }
        if (crc32(result) != target) {
            throw new IllegalStateException("forgery failed");
        }
        return result;
    }

    private static long withSuffix(final byte[] prefix, final long suffix) {
        final var crc = new CRC32();
        crc.update(prefix);
        crc.update(new byte[]{(byte) suffix, (byte) (suffix >> 8), (byte) (suffix >> 16), (byte) (suffix >> 24)});
        return crc.getValue();
    }
}
