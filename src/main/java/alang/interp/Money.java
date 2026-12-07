package alang.interp;

import alang.diag.Code;
import alang.diag.Span;
import alang.interp.Values.StrV;
import alang.types.PrimKind;
import java.math.BigInteger;

/**
 * Whole numbers of cents, and of other fractions, in the reference interpreter: parse_decimal, format_decimal, div_round
 * and allocate, exact with no float on the way. The C prelude does the same in al_parse_decimal, al_fmt_decimal,
 * al_div_round and al_allocate.
 */
final class Money {
    private Money() {}

    /** The most decimals parse_decimal and format_decimal take: 10^18 fits an i64. */
    static final int MAX_PLACES = 18;

    /** places, the decimals given to the builtin name, as an int; R0013 unless it is 0 to MAX_PLACES. */
    static int places(String name, PrimKind k, long places, Span at) {
        if (places < 0 || places > MAX_PLACES) {
            throw new Trap(Code.R0013, at, name + "() needs 0 to " + MAX_PLACES + " decimals, found " + IntOps.toString(k, places));
        }
        return (int) places;
    }

    /** parse_decimal(s, places), or null. */
    static Long parseDecimal(StrV s, int places, Meter cost) {
        cost.bytes(s.len);
        int i = 0;
        boolean neg = false;
        if (i < s.len && (s.b[i] == '+' || s.b[i] == '-')) neg = s.b[i++] == '-';
        // The magnitude, at most 2^63, in an unsigned long that never wraps: checked before each digit.
        long mag = 0;
        int digits = 0;
        int decimals = -1;
        final long limit = Long.MIN_VALUE; // 2^63 as unsigned
        for (; i < s.len; i++) {
            int c = s.b[i] & 0xff;
            if (c == '.') {
                if (decimals >= 0) return null;
                decimals = 0;
                continue;
            }
            if (c < '0' || c > '9') return null;
            digits++;
            if (decimals >= 0 && decimals == places) {
                if (c != '0') return null;
                continue;
            }
            if (decimals >= 0) decimals++;
            mag = times10Plus(mag, c - '0', limit);
            if (mag == -1) return null;
        }
        if (digits == 0) return null;
        for (int d = Math.max(decimals, 0); d < places; d++) {
            mag = times10Plus(mag, 0, limit);
            if (mag == -1) return null;
        }
        if (mag == limit) return neg ? Long.MIN_VALUE : null;
        return neg ? -mag : mag;
    }

    /** mag * 10 + d if it is at most limit (unsigned), else -1. */
    private static long times10Plus(long mag, int d, long limit) {
        if (Long.compareUnsigned(mag, Long.divideUnsigned(limit - d, 10)) > 0) return -1;
        return mag * 10 + d;
    }

    /** format_decimal(n, places): n of kind k as text with places decimals. */
    static byte[] formatDecimal(PrimKind k, long n, int places) {
        boolean neg = k.signed && n < 0;
        String digits = neg ? Long.toUnsignedString(-n) : k == PrimKind.U64 ? Long.toUnsignedString(n) : Long.toString(n);
        StringBuilder sb = new StringBuilder();
        if (neg) sb.append('-');
        for (int i = digits.length(); i <= places; i++) sb.append('0');
        sb.append(digits);
        if (places > 0) sb.insert(sb.length() - places, '.');
        return sb.toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    }

    /** div_round(a, b) of kind k: a / b rounded to the nearest, a half away from zero. */
    static long divRound(PrimKind k, long a, long b, Span at) {
        if (b == 0) throw new Trap(Code.R0002, at, "div_round by zero", TrapHints.divisionByZero(null));
        long q = IntOps.div(k, a, b, at);
        long r = IntOps.rem(k, a, b, at);
        if (r == 0) return q;
        if (k == PrimKind.U64) {
            return Long.compareUnsigned(r, b - r) >= 0 ? q + 1 : q;
        }
        // Magnitudes as unsigned longs: |b| may be 2^63.
        long ar = r < 0 ? -r : r;
        long ab = b < 0 ? -b : b;
        if (Long.compareUnsigned(ar, ab - ar) < 0) return q;
        return (a < 0) == (b < 0) ? q + 1 : q - 1;
    }

    /** allocate(total, weights): the parts, as longs. */
    static long[] allocate(long total, long[] w, Span at, Meter cost) {
        int n = w.length;
        cost.elements(n);
        BigInteger sum = BigInteger.ZERO;
        for (long x : w) {
            if (x < 0) throw new Trap(Code.R0013, at, "allocate() needs weights that are not negative, found " + x);
            sum = sum.add(BigInteger.valueOf(x));
        }
        if (sum.signum() == 0) throw new Trap(Code.R0013, at, "allocate() needs a weight above 0");
        if (sum.bitLength() > 63) throw IntOps.overflow(at, PrimKind.I64, "+");
        BigInteger mag = BigInteger.valueOf(total).abs();
        long[] parts = new long[n];
        long[] rem = new long[n];
        BigInteger given = BigInteger.ZERO;
        for (int i = 0; i < n; i++) {
            BigInteger[] qr = mag.multiply(BigInteger.valueOf(w[i])).divideAndRemainder(sum);
            parts[i] = qr[0].longValue();
            rem[i] = qr[1].longValue();
            given = given.add(qr[0]);
        }
        long left = mag.subtract(given).longValue();
        cost.elements(left * n);
        for (long k = 0; k < left; k++) {
            int best = -1;
            for (int i = 0; i < n; i++) {
                if (rem[i] > 0 && (best < 0 || rem[i] > rem[best])) best = i;
            }
            parts[best]++;
            rem[best] = 0;
        }
        if (total < 0) {
            for (int i = 0; i < n; i++) parts[i] = -parts[i];
        }
        return parts;
    }
}
