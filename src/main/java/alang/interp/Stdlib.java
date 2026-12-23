package alang.interp;

import alang.ast.Ast.Variant;
import alang.ast.Builtin;
import alang.diag.*;
import alang.interp.Values.*;
import alang.types.*;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * The standard library's functions in the reference interpreter. The C backend's prelude and generated
 * helpers implement each one the same way, with the same traps and messages; the order in which a
 * function checks its arguments is part of its behavior, since it decides which trap comes first.
 */
final class Stdlib {
    private Stdlib() {}

    // =================================================================== math

    /** x to the power n, checked: R0013 if n is negative, R0001 if the result does not fit x's type. */
    static long pow(PrimKind k, long x, PrimKind nk, long n, Span at) {
        if (nk.signed && n < 0) throw new Trap(Code.R0013, at, "pow exponent " + n + " is negative");
        Long r = powOrNull(k, x, n);
        if (r == null) throw IntOps.overflow(at, k, "pow");
        return r;
    }

    /** x to the power n, an n that is not negative (a u64 as its bit pattern), or null if it does not fit k. */
    static Long powOrNull(PrimKind k, long x, long n) {
        // |x| <= 1 needs no loop; otherwise every step at least doubles |r|, so the loop overflows within 64
        // steps, and since |r| only grows, a step overflows exactly when the result would.
        if (x == 0) return n == 0 ? 1L : 0L;
        if (x == 1) return 1L;
        if (k.signed && x == -1) return (n & 1) == 0 ? 1L : -1L;
        BigInteger r = BigInteger.ONE;
        BigInteger bx = IntOps.toBig(k, x);
        long left = n;
        while (left != 0) {
            r = r.multiply(bx);
            if (!k.fits(r)) return null;
            left--;
        }
        return r.longValue();
    }

    /** The magnitude of an integer as an unsigned 64-bit pattern (|MIN| of i64 is 2^63). */
    private static long magnitude(PrimKind k, long v) {
        return k.signed && v < 0 ? -v : v;
    }

    private static long gcdUnsigned(long a, long b) {
        while (b != 0) {
            long t = Long.remainderUnsigned(a, b);
            a = b;
            b = t;
        }
        return a;
    }

    /** An unsigned 64-bit result as a value of k, or R0001 naming {@code op}. */
    private static long fit(PrimKind k, long u, Span at, String op) {
        boolean ok = k == PrimKind.U64 || (u >= 0 && BigInteger.valueOf(u).compareTo(k.max()) <= 0);
        if (!ok) throw IntOps.overflow(at, k, op);
        return u;
    }

    static long gcd(PrimKind k, long a, long b, Span at) {
        return fit(k, gcdUnsigned(magnitude(k, a), magnitude(k, b)), at, "gcd");
    }

    static long lcm(PrimKind k, long a, long b, Span at) {
        if (a == 0 || b == 0) return 0;
        long ma = magnitude(k, a);
        long mb = magnitude(k, b);
        long q = Long.divideUnsigned(ma, gcdUnsigned(ma, mb));
        // q * mb must fit in 64 unsigned bits before it is checked against k.
        if (Long.compareUnsigned(mb, Long.divideUnsigned(-1L, q)) > 0) throw IntOps.overflow(at, k, "lcm");
        return fit(k, q * mb, at, "lcm");
    }

    /**
     * wrapping_add/sub/mul and saturating_add/sub/mul: the exact result, then either its low k.bits bits (as a
     * value of k) or the nearest value of k. Neither traps.
     */
    static long wrapOrSaturate(Builtin b, PrimKind k, long a, long y) {
        // The low 64 bits of a sum, difference or product are the same for signed and unsigned operands.
        long r;
        boolean over;
        boolean up;
        switch (b) {
            case WRAPPING_ADD, SATURATING_ADD -> {
                r = a + y;
                over = IntOps.addOverflows(k, a, y, r);
                up = !k.signed || y > 0;
            }
            case WRAPPING_SUB, SATURATING_SUB -> {
                r = a - y;
                over = IntOps.subOverflows(k, a, y, r);
                up = k.signed && y < 0;
            }
            default -> {
                r = a * y;
                over = IntOps.mulOverflows(k, a, y, r);
                up = !k.signed || (a < 0) == (y < 0);
            }
        }
        boolean wrap = b == Builtin.WRAPPING_ADD || b == Builtin.WRAPPING_SUB || b == Builtin.WRAPPING_MUL;
        if (wrap) return IntOps.truncate(k, r);
        if (!over) return r;
        return up ? IntOps.maxValue(k) : IntOps.minValue(k);
    }

    /** count_ones, leading_zeros and trailing_zeros of a value of k, over its k.bits bits. */
    static long bits(Builtin b, PrimKind k, long a) {
        long mask = k.bits == 64 ? -1L : (1L << k.bits) - 1;
        long u = a & mask;
        return switch (b) {
            case COUNT_ONES -> Long.bitCount(u);
            case LEADING_ZEROS -> Long.numberOfLeadingZeros(u) - (64 - k.bits);
            default -> u == 0 ? k.bits : Long.numberOfTrailingZeros(u);
        };
    }

    /** rotl (left) or rotr of a value of k by n bits, n taken modulo k.bits. */
    static long rotate(boolean left, PrimKind k, long a, PrimKind nk, long n) {
        int bits = k.bits;
        long r = IntOps.toBig(nk, n).mod(BigInteger.valueOf(bits)).longValue();
        int s = (int) (left ? r : (bits - r) % bits);
        long mask = bits == 64 ? -1L : (1L << bits) - 1;
        long u = a & mask;
        long out = s == 0 ? u : ((u << s) | (u >>> (bits - s))) & mask;
        if (bits == 64 || !k.signed) return out;
        return (out << (64 - bits)) >> (64 - bits);
    }

    /**
     * checked_add/sub/mul/div: the exact result if it is a value of k, else null (Option.None). Values of u64 are carried
     * as their bit pattern, as everywhere.
     */
    static Long checked(Builtin b, PrimKind k, long a, long y) {
        return switch (b) {
            case CHECKED_ADD -> IntOps.addOverflows(k, a, y, a + y) ? null : a + y;
            case CHECKED_SUB -> IntOps.subOverflows(k, a, y, a - y) ? null : a - y;
            case CHECKED_MUL -> IntOps.mulOverflows(k, a, y, a * y) ? null : a * y;
            default -> y == 0 || (k.signed && y == -1 && a == IntOps.minValue(k)) ? null
                : k.signed ? a / y : Long.divideUnsigned(a, y);
        };
    }

    /** rem_euclid(a, m): a % m, plus abs(m) when that is negative; R0002 if m is 0. */
    static long remEuclid(PrimKind k, long a, long m, Span at) {
        if (m == 0) throw new Trap(Code.R0002, at, "rem_euclid by zero", TrapHints.divisionByZero(null));
        long r = IntOps.rem(k, a, m, at);
        // r - m, for m < 0, lies between 0 and -m, a value of k even when m is the minimum.
        if (k.signed && r < 0) r = m < 0 ? r - m : r + m;
        return r;
    }

    /** div_euclid(a, m): a / m, moved down (m > 0) or up (m < 0) when a % m is negative; R0002 if m is 0. */
    static long divEuclid(PrimKind k, long a, long m, Span at) {
        if (m == 0) throw new Trap(Code.R0002, at, "div_euclid by zero", TrapHints.divisionByZero(null));
        long q = IntOps.div(k, a, m, at);
        if (k.signed && IntOps.rem(k, a, m, at) < 0) q = m > 0 ? q - 1 : q + 1;
        return q;
    }

    /** div_ceil(a, b): a / b, moved up when a remainder of the sign of b was cut off; R0002 if b is 0. */
    static long divCeil(PrimKind k, long a, long b, Span at) {
        if (b == 0) throw new Trap(Code.R0002, at, "div_ceil by zero", TrapHints.divisionByZero(null));
        long q = IntOps.div(k, a, b, at);
        long r = IntOps.rem(k, a, b, at);
        return r != 0 && (!k.signed || (r < 0) == (b < 0)) ? q + 1 : q;
    }

    /** mod_inverse(a, m): the x from 0 to m - 1 with a * x = 1 mod m, or null if there is none; R0013 unless m > 0. */
    static Long modInverse(PrimKind k, long a, long m, Span at) {
        BigInteger bm = IntOps.toBig(k, m);
        if (bm.signum() <= 0) throw new Trap(Code.R0013, at, "mod_inverse() needs a modulus above 0, found " + IntOps.toString(k, m));
        BigInteger ba = IntOps.toBig(k, a);
        return ba.gcd(bm).equals(BigInteger.ONE) ? (Long) ba.modInverse(bm).longValue() : null;
    }

    /** mul_mod(a, b, m): (a * b) mod m, exactly, between 0 and m - 1; R0013 unless m > 0. */
    static long mulMod(PrimKind k, long a, long b, long m, Span at) {
        BigInteger bm = IntOps.toBig(k, m);
        if (bm.signum() <= 0) throw new Trap(Code.R0013, at, "mul_mod() needs a modulus above 0, found " + IntOps.toString(k, m));
        return IntOps.toBig(k, a).multiply(IntOps.toBig(k, b)).mod(bm).longValue();
    }

    /** pow_mod(b, e, m): b^e mod m, exactly, between 0 and m - 1; R0013 unless e >= 0 and m > 0. */
    static long powMod(PrimKind k, long b, long e, long m, Span at, Meter meter) {
        BigInteger bm = IntOps.toBig(k, m);
        BigInteger be = IntOps.toBig(k, e);
        if (be.signum() < 0) throw new Trap(Code.R0013, at, "pow_mod() needs an exponent >= 0, found " + IntOps.toString(k, e));
        if (bm.signum() <= 0) throw new Trap(Code.R0013, at, "pow_mod() needs a modulus above 0, found " + IntOps.toString(k, m));
        meter.elements(be.bitLength());
        return IntOps.toBig(k, b).modPow(be, bm).longValue();
    }

    /** An element of an array or list of numbers of kind k, as f64(x) converts it. */
    static double toF64(PrimKind k, Object v) {
        if (k.isFloat) return (Double) v;
        long x = (Long) v;
        if (k == PrimKind.U64 && x < 0) return IntOps.toBig(k, x).doubleValue();
        return (double) x;
    }

    /** The elements added first to last, divided by their number. */
    static double mean(double[] d) {
        double s = 0.0;
        for (double x : d) s += x;
        return s / d.length;
    }

    /** The mean of the squared distances from mean, each added first to last. */
    static double variance(double[] d, double mean) {
        double s = 0.0;
        for (double x : d) {
            double t = x - mean;
            s += t * t;
        }
        return s / d.length;
    }

    /** The middle element in the order of sort, or the mean of the two middle ones; sorts d. */
    static double median(double[] d) {
        Arrays.sort(d);
        int n = d.length;
        return n % 2 == 1 ? d[n / 2] : (d[n / 2 - 1] + d[n / 2]) / 2.0;
    }

    /** percentile(xs, p) of the numbers d, which it sorts: linear between the two nearest ranks. */
    static double percentile(double[] d, double p) {
        Arrays.sort(d);
        int n = d.length;
        double h = p / 100.0 * (double) (n - 1);
        int lo = (int) Math.floor(h);
        if (lo >= n - 1) return d[n - 1];
        double frac = h - lo;
        if (frac == 0.0 || d[lo] == d[lo + 1]) return d[lo];
        return d[lo] + (d[lo + 1] - d[lo]) * frac;
    }

    /** mode(xs) of the integers v, which it sorts (as unsigned for a u64): the smallest of the most frequent. */
    static long mode(long[] v, boolean unsigned) {
        if (unsigned) for (int i = 0; i < v.length; i++) v[i] ^= Long.MIN_VALUE;
        Arrays.sort(v);
        long best = v[0];
        int bestCount = 0;
        for (int i = 0; i < v.length; ) {
            int j = i;
            while (j < v.length && v[j] == v[i]) j++;
            if (j - i > bestCount) {
                bestCount = j - i;
                best = v[i];
            }
            i = j;
        }
        return unsigned ? best ^ Long.MIN_VALUE : best;
    }

    /** SplitMix64: advances state[0] and returns the next number. */
    static long nextRandom(long[] state) {
        long z = state[0] += 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    /**
     * A number from lo to hi (lo <= hi), each equally likely: drawn again while it is below 2^64 mod (hi - lo + 1),
     * so that the numbers left are a whole number of runs of the range.
     */
    static long randomInt(long[] state, long lo, long hi) {
        long range = hi - lo + 1;
        if (range == 0) return nextRandom(state);
        long threshold = Long.remainderUnsigned(-range, range);
        long x = nextRandom(state);
        while (Long.compareUnsigned(x, threshold) < 0) x = nextRandom(state);
        return lo + Long.remainderUnsigned(x, range);
    }

    /** Fisher-Yates, from the last element down: element i is exchanged with one from 0 to i. */
    static void shuffle(Object xs, long[] state, Meter meter) {
        int n = length(xs);
        if (xs instanceof StrV) meter.bytes(n); else meter.elements(n);
        for (int i = n - 1; i > 0; i--) exchange(xs, i, (int) randomInt(state, 0, i));
    }

    static Object clamp(Type t, Object x, Object lo, Object hi, Span at) {
        PrimKind k = Type.kind(t);
        if (k.isFloat) {
            double dx = (Double) x;
            double dlo = (Double) lo;
            double dhi = (Double) hi;
            if (!(dlo <= dhi)) throw clampTrap(t, lo, hi, at);
            return dx < dlo ? lo : dx > dhi ? hi : x;
        }
        long lx = (Long) x;
        if (IntOps.compare(k, (Long) lo, (Long) hi) > 0) throw clampTrap(t, lo, hi, at);
        if (IntOps.compare(k, lx, (Long) lo) < 0) return lo;
        if (IntOps.compare(k, lx, (Long) hi) > 0) return hi;
        return x;
    }

    private static Trap clampTrap(Type t, Object lo, Object hi, Span at) {
        return new Trap(Code.R0013, at, "clamp needs lo <= hi, found lo " + text(lo, t) + " and hi " + text(hi, t));
    }

    /**
     * round(d, decimals): the float (an f32 with f32) nearest to the exact value of d rounded to that many digits
     * after the point, halves away from zero, with the sign of d. NaN, the infinities and floats too large to have a
     * fraction are d.
     */
    static double roundTo(double d, int decimals, boolean f32) {
        if (Double.isNaN(d) || Double.isInfinite(d) || Math.abs(d) >= (f32 ? 0x1p23 : 0x1p52)) return d;
        String text = new BigDecimal(d).setScale(decimals, RoundingMode.HALF_UP).toString();
        double r = f32 ? Float.parseFloat(text) : Double.parseDouble(text);
        return Math.copySign(r, d);
    }

    /** Halves away from zero, as C's round(); exact, since d - trunc(d) and trunc(d) +- 1 are. */
    static double round(double d) {
        if (Double.isNaN(d) || Double.isInfinite(d)) return d;
        double t = trunc(d);
        double frac = d - t;
        if (frac >= 0.5) return t + 1.0;
        if (frac <= -0.5) return t - 1.0;
        return t;
    }

    static double trunc(double d) {
        return d < 0 ? Math.ceil(d) : Math.floor(d);
    }

    // =================================================================== characters

    static boolean isDigit(long c) {
        return c >= '0' && c <= '9';
    }

    static boolean isUpper(long c) {
        return c >= 'A' && c <= 'Z';
    }

    static boolean isLower(long c) {
        return c >= 'a' && c <= 'z';
    }

    static boolean isAlpha(long c) {
        return isUpper(c) || isLower(c);
    }

    static boolean isSpace(long c) {
        return c == ' ' || (c >= '\t' && c <= '\r');
    }

    static long toUpper(long c) {
        return isLower(c) ? c - 32 : c;
    }

    static long toLower(long c) {
        return isUpper(c) ? c + 32 : c;
    }

    static boolean isHexDigit(long c) {
        return isDigit(c) || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F';
    }

    /**
     * s with the case of each character changed (upper 1: to uppercase, 0: to lowercase, 2: the first to uppercase and
     * the rest to lowercase) where its new case has as many bytes in UTF-8, so that the text keeps its length; bytes
     * that are not UTF-8 are kept. As the C backend's al_case_into.
     */
    static StrV mapCase(StrV s, int upper, Meter cost) {
        cost.bytes((long) s.cap + s.len);
        return mapCase(s, upper);
    }

    /** As {@link #mapCase(StrV, int, Meter)}, its cost counted by the caller. */
    static StrV mapCase(StrV s, int upper) {
        StrV r = StrV.of(s.b, s.len, s.cap);
        for (int i = 0; i < s.len; ) {
            long d = utf8Next(s.b, s.len, i);
            int len = (int) (d & 7);
            if ((d & 0x80) != 0) {
                long cp = d >>> 8;
                boolean up = upper == 2 ? i == 0 : upper == 1;
                long m = cp < 0x80 ? (up ? toUpper(cp) : toLower(cp)) : (up ? Unicode.toUpper(cp) : Unicode.toLower(cp));
                if (Unicode.utf8Length(m) == len) put(r.b, i, m, len);
            }
            i += len;
        }
        return r;
    }

    private static void put(byte[] b, int at, long cp, int len) {
        if (len == 1) {
            b[at] = (byte) cp;
            return;
        }
        long v = cp;
        for (int k = len - 1; k > 0; k--) {
            b[at + k] = (byte) (0x80 | (v & 0x3F));
            v >>= 6;
        }
        b[at] = (byte) ((len == 2 ? 0xC0 : len == 3 ? 0xE0 : 0xF0) | v);
    }

    /** Whether a and b are the same text but for case: character by character, Unicode.fold of each the same. */
    static boolean eqIgnoreCase(StrV a, StrV b) {
        int i = 0;
        int j = 0;
        while (i < a.len && j < b.len) {
            long x = utf8Next(a.b, a.len, i);
            long y = utf8Next(b.b, b.len, j);
            if (fold(a.b, i, x) != fold(b.b, j, y)) return false;
            i += (int) (x & 7);
            j += (int) (y & 7);
        }
        return i == a.len && j == b.len;
    }

    /** The fold of the character utf8Next decoded at b[i], or 0x110000 + the byte that is not UTF-8. */
    private static long fold(byte[] b, int i, long d) {
        return (d & 0x80) == 0 ? 0x110000 + (b[i] & 0xFF) : Unicode.fold(d >>> 8);
    }

    // =================================================================== text

    /** What a text function looks for: the bytes of a str, or a single u8 byte. */
    static byte[] pattern(Object v, Meter cost) {
        if (!(v instanceof StrV s)) return new byte[] {(byte) (long) (Long) v};
        cost.bytes(s.len);
        return Arrays.copyOf(s.b, s.len);
    }

    /**
     * The first position at or after {@code from} where {@code n} occurs in the first {@code hn} bytes of h, or -1.
     * It costs an element, a byte for each position it looks at, and an element and the bytes that match for
     * each position that starts like n: a pattern that almost matches everywhere costs its length at every position.
     */
    static int find(byte[] h, int hn, byte[] n, int from, Meter cost) {
        cost.elements(1);
        if (n.length == 0) return from <= hn ? from : -1;
        return scan(h, n, from, hn - n.length, 1, cost);
    }

    /**
     * The first position from begin, stepping by step (1 or -1) and not past end, where n (not empty) occurs in h, or
     * -1; what {@link #find} and {@link #findLast} cost.
     */
    private static int scan(byte[] h, byte[] n, int begin, int end, int step, Meter cost) {
        byte first = n[0];
        int i = begin;
        // The candidates' cost is passed on in batches, often enough that one search cannot outrun the budget.
        long pending = 0;
        for (; step > 0 ? i <= end : i >= end; i += step) {
            if (h[i] != first) continue;
            int k = Arrays.mismatch(h, i + 1, i + n.length, n, 1, n.length);
            pending += Meter.ELEMENT + (k < 0 ? n.length - 1 : k + 1);
            if (k < 0) {
                cost.units(pending + (step * (i - begin) + 1L));
                return i;
            }
            if (pending >= FIND_BATCH) {
                cost.units(pending);
                pending = 0;
            }
        }
        cost.units(pending + Math.max(0, step * (i - begin)));
        return -1;
    }

    /** The units a search gathers before it charges them: a few thousand steps' worth of work. */
    private static final long FIND_BATCH = 1 << 18;

    static boolean startsWith(StrV s, byte[] p, Meter cost) {
        cost.bytes(p.length);
        return p.length <= s.len && Arrays.equals(s.b, 0, p.length, p, 0, p.length);
    }

    static boolean endsWith(StrV s, byte[] p, Meter cost) {
        cost.bytes(p.length);
        return p.length <= s.len && Arrays.equals(s.b, s.len - p.length, s.len, p, 0, p.length);
    }

    /** The position of the first element of a list or array equal to x, or -1. */
    static long indexOf(Object xs, Object x, Type elem, Meter cost) {
        return indexOf(xs, x, elem, 0, cost);
    }

    /** The position of the first element of a list or array at or after from equal to x, or -1. */
    static long indexOf(Object xs, Object x, Type elem, int from, Meter cost) {
        for (int i = from; i < length(xs); i++) {
            cost.elements(1);
            if (Values.equal(items(xs)[i], x, elem, cost)) return i;
        }
        return -1;
    }

    /** The position of the last element of a list or array equal to x, or -1. */
    static long lastIndexOf(Object xs, Object x, Type elem, Meter cost) {
        for (int i = length(xs) - 1; i >= 0; i--) {
            cost.elements(1);
            if (Values.equal(items(xs)[i], x, elem, cost)) return i;
        }
        return -1;
    }

    /**
     * The last position where {@code n} occurs in the first {@code hn} bytes of h, or -1; hn for an empty n. It costs
     * what {@link #find} costs, looking from the end.
     */
    static int findLast(byte[] h, int hn, byte[] n, Meter cost) {
        cost.elements(1);
        if (n.length == 0) return hn;
        return scan(h, n, hn - n.length, 0, -1, cost);
    }

    /** dedup(mut xs): removes each element of a list (byte of a str) equal to the one before it. */
    static void dedup(Object xs, Type t, Meter cost) {
        if (xs instanceof StrV s) {
            cost.bytes(s.len);
            int w = 0;
            for (int i = 0; i < s.len; i++) if (w == 0 || s.b[w - 1] != s.b[i]) s.b[w++] = s.b[i];
            s.len = w;
            return;
        }
        ListV l = (ListV) xs;
        Type elem = Type.elementOf(t);
        int w = 0;
        for (int i = 0; i < l.len; i++) {
            cost.elements(1);
            if (w == 0 || !Values.equal(l.items[w - 1], l.items[i], elem, cost)) l.items[w++] = l.items[i];
        }
        Arrays.fill(l.items, w, l.len, null);
        l.len = w;
    }

    /**
     * next_permutation(mut xs): the next order of the elements in the order of sort, and true; after the last, the
     * first (ascending) and false. Exchanges and reversals only, so equal elements are never told apart.
     */
    static boolean nextPermutation(Object xs, Type t, Meter cost) {
        Type elem = Type.elementOf(t);
        int n = length(xs);
        cost.elements(n);
        int i = n - 2;
        while (i >= 0 && compare(at(xs, i), at(xs, i + 1), elem, cost) >= 0) i--;
        if (i >= 0) {
            int j = n - 1;
            while (compare(at(xs, j), at(xs, i), elem, cost) <= 0) j--;
            exchange(xs, i, j);
        }
        for (int a = i + 1, b = n - 1; a < b; a++, b--) exchange(xs, a, b);
        return i >= 0;
    }

    private static Object at(Object xs, int i) {
        if (xs instanceof StrV s) return (long) (s.b[i] & 0xFF);
        return items(xs)[i];
    }

    /** The storage of an array or list, whose first {@link #length} elements are in use. */
    static Object[] items(Object xs) {
        return xs instanceof ListV l ? l.items : xs instanceof DequeV d ? d.asList().items : ((ArrV) xs).items;
    }

    /** The number of elements of an array, list or map, or bytes of a str. */
    static int length(Object container) {
        return switch (container) {
            case ArrV a -> a.items.length;
            case ListV l -> l.len;
            case StrV s -> s.len;
            case MapV m -> m.len;
            case DequeV d -> d.len;
            default -> throw new IllegalStateException();
        };
    }

    static void exchange(Object xs, int i, int j) {
        if (xs instanceof StrV s) {
            byte t = s.b[i];
            s.b[i] = s.b[j];
            s.b[j] = t;
            return;
        }
        Object[] items = items(xs);
        Object t = items[i];
        items[i] = items[j];
        items[j] = t;
    }

    /** unique(mut xs): keeps the first of the elements (bytes) that are ==, in their order. */
    static void unique(Object xs, Type t, Meter cost) {
        if (xs instanceof StrV s) {
            boolean[] seen = new boolean[256];
            cost.bytes(s.len);
            int w = 0;
            for (int i = 0; i < s.len; i++) {
                int b = s.b[i] & 0xFF;
                if (!seen[b]) {
                    seen[b] = true;
                    s.b[w++] = s.b[i];
                }
            }
            s.len = w;
            return;
        }
        ListV l = (ListV) xs;
        Type elem = Type.elementOf(t);
        int w = 0;
        for (int i = 0; i < l.len; i++) {
            boolean dup = false;
            cost.elements(w + 1);
            for (int j = 0; j < w && !dup; j++) dup = Values.equal(l.items[j], l.items[i], elem, cost);
            if (!dup) l.items[w++] = l.items[i];
        }
        Arrays.fill(l.items, w, l.len, null);
        l.len = w;
    }

    /** frequencies(xs): each element (byte) with the number of times it occurs, in a map of type mt. */
    static MapV frequencies(Object xs, Type.MapT mt, Span at, Meter cost) {
        cost.slots(2L * mt.cap());
        MapV m = new MapV(new Object[mt.cap()], new Object[mt.cap()], 0);
        int n = length(xs);
        for (int i = 0; i < n; i++) {
            cost.elements(1);
            Object k = Values.coerce(at(xs, i), mt.key(), cost);
            int f = find(m.keys, m.len, k, mt.key(), cost);
            if (f >= 0) m.vals[f] = (Long) m.vals[f] + 1;
            else mapPut(m, Values.copy(k, cost), 1L, mt.key(), at, cost);
        }
        return m;
    }

    /**
     * binary_search(xs, x): the first position whose element is not before x in the order of sort, if that element
     * is equal to x; otherwise -1. The C backend searches the same positions in the same order.
     */
    static long binarySearch(Object[] items, int n, Object x, Type elem, Meter cost) {
        int lo = bound(items, n, x, elem, false, cost);
        cost.elements(1);
        return lo < n && compare(items[lo], x, elem, cost) == 0 ? lo : -1;
    }

    /**
     * lower_bound(xs, x), or upper_bound with {@code upper}: the first of the n positions whose element is not before x
     * (is after x) in the order of sort.
     */
    static int bound(Object[] items, int n, Object x, Type elem, boolean upper, Meter cost) {
        int lo = 0;
        int hi = n;
        while (lo < hi) {
            int mid = lo + (hi - lo) / 2;
            cost.elements(1);
            int cmp = compare(items[mid], x, elem, cost);
            if (upper ? cmp <= 0 : cmp < 0) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }

    /** The non-overlapping occurrences of p in s, left to right; R0013 if p is empty. */
    static long count(StrV s, byte[] p, Span at, Meter cost) {
        if (p.length == 0) throw new Trap(Code.R0013, at, "count pattern is empty");
        long n = 0;
        for (int hit = find(s.b, s.len, p, 0, cost); hit >= 0; hit = find(s.b, s.len, p, hit + p.length, cost)) n++;
        return n;
    }

    /** The elements of a list or array equal to x. */
    static long count(Object xs, Object x, Type elem, Meter cost) {
        Object[] items = items(xs);
        int n = length(xs);
        long k = 0;
        for (int i = 0; i < n; i++) {
            cost.elements(1);
            if (Values.equal(items[i], x, elem, cost)) k++;
        }
        return k;
    }

    /** trim (both ends), trim_start (only the start) or trim_end (only the end), as a str of the capacity of s. */
    static StrV trim(StrV s, boolean front, boolean back, Meter cost) {
        cost.bytes((long) s.cap + s.len);
        int start = 0;
        int end = s.len;
        while (front && start < end && isSpace(s.b[start] & 0xFF)) start++;
        while (back && end > start && isSpace(s.b[end - 1] & 0xFF)) end--;
        return new StrV(Arrays.copyOfRange(s.b, start, end), end - start, s.cap);
    }

    /**
     * trim(s, chars), trim_start and trim_end: s without the characters of chars at its start (front) and end (back).
     * A character is a well-formed UTF-8 sequence, or a byte that starts none (see {@link #utf8Next}); one at the end
     * is the shortest well-formed sequence that ends there, or else the last byte. It is removed when chars has the
     * same bytes as one of its own characters. It costs the bytes of s and of chars for each character it looks at.
     */
    static StrV trimChars(StrV s, byte[] chars, boolean front, boolean back, Meter cost) {
        cost.bytes((long) s.cap + s.len);
        int start = 0;
        int end = s.len;
        while (front && start < end) {
            int l = (int) (utf8Next(s.b, end, start) & 7);
            if (!hasChar(chars, s.b, start, l, cost)) break;
            start += l;
        }
        while (back && end > start) {
            int l = lastCharLength(s.b, start, end);
            if (!hasChar(chars, s.b, end - l, l, cost)) break;
            end -= l;
        }
        return new StrV(Arrays.copyOfRange(s.b, start, end), end - start, s.cap);
    }

    /** The length of the character that ends at b[end - 1], b[start..end) being looked at: see {@link #trimChars}. */
    private static int lastCharLength(byte[] b, int start, int end) {
        for (int k = 1; k <= 4 && end - k >= start; k++) {
            long d = utf8Next(b, end, end - k);
            if ((d & 0x80) != 0 && (d & 7) == k) return k;
        }
        return 1;
    }

    /** Whether the l bytes b[at..at + l) are one of the characters of chars. */
    private static boolean hasChar(byte[] chars, byte[] b, int at, int l, Meter cost) {
        cost.bytes(chars.length);
        for (int i = 0; i < chars.length; ) {
            int k = (int) (utf8Next(chars, chars.length, i) & 7);
            if (k == l && Arrays.equals(chars, i, i + k, b, at, at + l)) return true;
            i += k;
        }
        return false;
    }

    /** Whether a position is within 0..len; a u64 above 2^63 is a negative long, and so is not. */
    static boolean within(long v, int len) {
        return v >= 0 && v <= len;
    }

    /** A copy of xs[from..to] of type {@code t}: the type of xs, or a list for an array. */
    static Object slice(Object xs, Type t, long from, PrimKind fk, long to, PrimKind tk, Span at, Meter cost) {
        int len = length(xs);
        if (!within(from, len) || !within(to, len) || from > to) {
            throw new Trap(Code.R0003, at, "slice " + IntOps.toString(fk, from) + ".." + IntOps.toString(tk, to)
                + " is out of range for length " + len);
        }
        int f = (int) from;
        int n = (int) (to - from);
        if (xs instanceof StrV s) {
            cost.bytes(s.cap + (long) n);
            return new StrV(Arrays.copyOfRange(s.b, f, f + n), n, s.cap);
        }
        Object[] items = items(xs);
        Object[] out = new Object[((Type.ListT) t).cap()];
        cost.slots(out.length);
        cost.elements(n);
        for (int i = 0; i < n; i++) out[i] = Values.copy(items[f + i], cost);
        return new ListV(out, n);
    }

    /**
     * The pieces of s between occurrences of sep, or (sep null) between runs of whitespace, as a value of
     * type t. Each piece is checked in turn: first that the list has room for it, then that it fits.
     */
    static ListV split(String name, StrV s, byte[] sep, Type.ListT t, Span at, Meter cost) {
        cost.slots(t.cap());
        ListV r = new ListV(new Object[t.cap()], 0);
        fill(name, r, s, sep, t, false, at, cost);
        return r;
    }

    /**
     * try_split and try_words: the pieces of {@code s} into the list {@code r} of type {@code t}, replacing what
     * it held. Returns false, and leaves the list empty, when they do not fit.
     */
    static boolean trySplit(ListV r, StrV s, byte[] sep, Type.ListT t, Span at, Meter cost) {
        return fill(sep != null ? "split" : "words", r, s, sep, t, true, at, cost);
    }

    /** split (a null {@code sep}: words) into {@code r}; with {@code tryOnly}, false instead of a trap when it does not fit. */
    private static boolean fill(String name, ListV r, StrV s, byte[] sep, Type.ListT t, boolean tryOnly, Span at, Meter cost) {
        int k = ((Type.Str) t.elem()).cap();
        r.len = 0;
        if (sep != null) {
            if (sep.length == 0) throw new Trap(Code.R0013, at, "split separator is empty");
            int pos = 0;
            while (true) {
                int hit = find(s.b, s.len, sep, pos, cost);
                int end = hit < 0 ? s.len : hit;
                if (!piece(name, r, s, pos, end, k, t, tryOnly, at, cost)) return false;
                if (hit < 0) break;
                pos = end + sep.length;
            }
        } else {
            int i = 0;
            while (true) {
                int from = i;
                while (i < s.len && isSpace(s.b[i] & 0xFF)) i++;
                if (i == s.len) {
                    cost.bytes(i - from);
                    break;
                }
                int start = i;
                while (i < s.len && !isSpace(s.b[i] & 0xFF)) i++;
                cost.bytes(i - from);
                if (!piece(name, r, s, start, i, k, t, tryOnly, at, cost)) return false;
            }
        }
        return true;
    }

    static boolean piece(String name, ListV r, StrV s, int from, int to, int k, Type.ListT t, boolean tryOnly, Span at,
            Meter cost) {
        if (tryOnly && (r.len == r.items.length || to - from > k)) {
            r.len = 0;
            return false;
        }
        if (r.len == r.items.length) {
            throw new Trap(Code.R0004, at, name + " makes more than " + r.items.length + " pieces, the capacity of " + t,
                TrapHints.pieces(name));
        }
        if (to - from > k) {
            throw new Trap(Code.R0004, at, name + " piece of " + (to - from) + " bytes exceeds str capacity " + k,
                TrapHints.pieces(name));
        }
        cost.units(Meter.ELEMENT + k);
        r.items[r.len++] = new StrV(Arrays.copyOfRange(s.b, from, to), to - from, k);
        return true;
    }

    /**
     * split_csv and try_split_csv (tryOnly): the fields of the CSV record s into r, replacing what it held. False, with r
     * empty, where split_csv traps: when a field or the count does not fit, or the quotes are not well formed. The C
     * prelude's al_csv_field reads the same fields, and the generated code checks them in the same order.
     */
    static boolean csv(String name, ListV r, StrV s, byte sep, Type.ListT t, boolean tryOnly, Span at, Meter cost) {
        int k = ((Type.Str) t.elem()).cap();
        int n = s.len > 0 && s.b[s.len - 1] == '\r' ? s.len - 1 : s.len;
        r.len = 0;
        int pos = 0;
        byte[] field = new byte[n];
        while (pos <= n) {
            String bad = null;
            if (r.len == r.items.length) {
                if (tryOnly) return emptied(r);
                throw new Trap(Code.R0004, at, name + " makes more than " + r.items.length + " pieces, the capacity of " + t,
                TrapHints.pieces(name));
            }
            int i = pos;
            int len = 0;
            if (i < n && s.b[i] == '"') {
                i++;
                while (true) {
                    if (i >= n) {
                        bad = "the quoted field at byte " + pos + " has no closing quote";
                        break;
                    }
                    if (s.b[i] == '"') {
                        if (i + 1 < n && s.b[i + 1] == '"') {
                            field[len++] = '"';
                            i += 2;
                            continue;
                        }
                        i++;
                        break;
                    }
                    field[len++] = s.b[i++];
                }
                if (bad == null && i < n && s.b[i] != sep) bad = "text after the closing quote of a field, at byte " + i;
            } else {
                while (i < n && s.b[i] != sep) field[len++] = s.b[i++];
            }
            cost.bytes(i - pos);
            if (bad != null) {
                if (tryOnly) return emptied(r);
                throw new Trap(Code.R0013, at, name + ": " + bad);
            }
            if (len > k) {
                if (tryOnly) return emptied(r);
                throw new Trap(Code.R0004, at, name + " piece of " + len + " bytes exceeds str capacity " + k,
                    TrapHints.pieces(name));
            }
            cost.units(Meter.ELEMENT + k);
            r.items[r.len++] = StrV.of(field, len, k);
            pos = i < n ? i + 1 : n + 1;
        }
        return true;
    }

    private static boolean emptied(ListV r) {
        r.len = 0;
        return false;
    }

    static StrV join(Object parts, byte[] sep, Type.Str t, Span at, Meter cost) {
        Object[] items = parts instanceof ListV l ? l.items : ((ArrV) parts).items;
        int n = parts instanceof ListV l ? l.len : items.length;
        cost.elements(n);
        long need = 0;
        for (int i = 0; i < n; i++) need += ((StrV) items[i]).len + (i > 0 ? sep.length : 0);
        if (need > t.cap()) {
            throw new Trap(Code.R0004, at, "join needs " + need + " bytes, more than str capacity " + t.cap(),
                TrapHints.resultText("join"));
        }
        cost.bytes(t.cap() + need);
        StrV r = new StrV(new byte[(int) need], 0, t.cap());
        for (int i = 0; i < n; i++) {
            if (i > 0) put(r, sep, 0, sep.length);
            StrV p = (StrV) items[i];
            put(r, p.b, 0, p.len);
        }
        return r;
    }

    private static void put(StrV r, byte[] b, int from, int n) {
        System.arraycopy(b, from, r.b, r.len, n);
        r.len += n;
    }

    static StrV replace(StrV s, byte[] from, byte[] to, Type.Str t, Span at, Meter cost) {
        if (from.length == 0) throw new Trap(Code.R0013, at, "replace pattern is empty");
        long need = s.len;
        for (int hit = find(s.b, s.len, from, 0, cost); hit >= 0; hit = find(s.b, s.len, from, hit + from.length, cost)) {
            need += to.length - from.length;
        }
        if (need > t.cap()) {
            throw new Trap(Code.R0004, at, "replace needs " + need + " bytes, more than str capacity " + t.cap(),
                TrapHints.resultText("replace"));
        }
        cost.bytes(t.cap() + need);
        StrV r = new StrV(new byte[(int) need], 0, t.cap());
        int pos = 0;
        for (int hit = find(s.b, s.len, from, 0, cost); hit >= 0; hit = find(s.b, s.len, from, pos, cost)) {
            put(r, s.b, pos, hit - pos);
            put(r, to, 0, to.length);
            pos = hit + from.length;
        }
        put(r, s.b, pos, s.len - pos);
        return r;
    }

    /**
     * The value of decimal text: an optional + or -, then at least one digit, nothing else. Null if the
     * text has another form. More than 20 digits after the leading zeros fit no integer type, so the value
     * is then +-2^64 (which fits none either) instead of a number that takes time to build.
     */
    private static BigInteger decimal(StrV s, Meter cost) {
        cost.bytes(s.len);
        int i = 0;
        if (s.len > 0 && (s.b[0] == '+' || s.b[0] == '-')) i = 1;
        if (i == s.len) return null;
        for (int j = i; j < s.len; j++) if (!isDigit(s.b[j])) return null;
        while (i < s.len - 1 && s.b[i] == '0') i++;
        BigInteger v = s.len - i > 40 ? BEYOND_128_BITS : new BigInteger(new String(s.b, i, s.len - i, StandardCharsets.US_ASCII));
        return s.b[0] == '-' ? v.negate() : v;
    }

    /** 2^128: neither it nor its negation fits an integer type. */
    private static final BigInteger BEYOND_128_BITS = BigInteger.ONE.shiftLeft(128);

    static boolean isInt(StrV s, Meter cost) {
        BigInteger v = decimal(s, cost);
        return v != null && PrimKind.I64.fits(v);
    }

    /** The conversion of text to an integer type: R0009 unless it is decimal text that fits. */
    static Object parseInt(StrV s, PrimKind to, Span at, Meter cost) {
        BigInteger v = decimal(s, cost);
        if (v == null || !to.fits(v)) {
            throw cannotConvert(s, " to " + to.name + (v == null ? ": not a decimal integer" : ": out of range"), at);
        }
        return IntOps.of(to, v);
    }

    /** R0009: cannot convert s (quoted) and then {@code why}. */
    private static Trap cannotConvert(StrV s, String why, Span at) {
        ByteArrayOutputStream msg = new ByteArrayOutputStream();
        msg.writeBytes("cannot convert ".getBytes(StandardCharsets.UTF_8));
        Format.format(ByteSink.of(msg), s, new Type.Str(s.cap), true);
        msg.writeBytes(why.getBytes(StandardCharsets.UTF_8));
        return new Trap(Code.R0009, at, msg.toByteArray());
    }

    /** 2^53: every integer up to it is an f64. */
    private static final long EXACT_MAX = 1L << 53;

    /** The powers of ten that are f64s: 1e0 to 1e22. */
    private static final double[] POW10 = {
        1e0, 1e1, 1e2, 1e3, 1e4, 1e5, 1e6, 1e7, 1e8, 1e9, 1e10, 1e11, 1e12, 1e13, 1e14, 1e15, 1e16, 1e17, 1e18,
        1e19, 1e20, 1e21, 1e22};

    /** What {@link #decimalFloat} found: no decimal number, one too precise to convert exactly, or its value. */
    private static final int NOT_DECIMAL = 0;
    private static final int TOO_PRECISE = 1;
    private static final int EXACT = 2;

    /**
     * Decimal text as an f64: an optional + or -, then digits with at most one `.` among them, then, optionally, an
     * exponent: e or E, an optional + or -, and digits (`1.5e3`, `2E-4`). It is
     * M * 10^E with M the digits between the first and last that are not 0; the text converts when M is at
     * most 2^53 and 10^E (or M * 10^(E - 22) and 10^22) is an f64 too, so that one multiplication or division
     * rounds the exact value to the nearest f64. The C backend's al_parse_f64 is the same algorithm. Returns
     * the kind, and the value in {@code out[0]}.
     */
    private static int decimalFloat(StrV s, double[] out, Meter cost) {
        cost.bytes(2L * s.len);
        int i = 0;
        boolean negative = s.len > 0 && s.b[0] == '-';
        if (s.len > 0 && (s.b[0] == '+' || s.b[0] == '-')) i = 1;
        int digits = 0;
        int beforePoint = -1;
        int first = -1;
        int last = -1;
        // The digits end at an e or E, followed by the exponent: an optional + or -, then at least one digit.
        int end = s.len;
        long exponent = 0;
        for (int j = i; j < s.len; j++) {
            if (s.b[j] != 'e' && s.b[j] != 'E') continue;
            end = j;
            int k = j + 1;
            boolean minus = k < s.len && s.b[k] == '-';
            if (k < s.len && (s.b[k] == '+' || s.b[k] == '-')) k++;
            if (k == s.len) return NOT_DECIMAL;
            for (; k < s.len; k++) {
                if (!isDigit(s.b[k])) return NOT_DECIMAL;
                // Capped far beyond any f64, and beyond what the up to 1 048 576 digits before it can make up
                // for, so that a capped exponent is still rejected; and still far from overflowing a long.
                if (exponent < 1_000_000_000) exponent = exponent * 10 + (s.b[k] - '0');
            }
            if (minus) exponent = -exponent;
            break;
        }
        for (int j = i; j < end; j++) {
            byte c = s.b[j];
            if (c == '.') {
                if (beforePoint >= 0) return NOT_DECIMAL;
                beforePoint = digits;
            } else if (isDigit(c)) {
                if (c != '0') {
                    if (first < 0) first = digits;
                    last = digits;
                }
                digits++;
            } else {
                return NOT_DECIMAL;
            }
        }
        if (digits == 0) return NOT_DECIMAL;
        if (beforePoint < 0) beforePoint = digits;
        if (first < 0) {
            out[0] = negative ? -0.0 : 0.0;
            return EXACT;
        }
        if (last - first >= 16) return TOO_PRECISE;
        long m = 0;
        int k = 0;
        for (int j = i; j < end; j++) {
            if (s.b[j] == '.') continue;
            if (k >= first && k <= last) m = m * 10 + (s.b[j] - '0');
            k++;
        }
        if (m > EXACT_MAX) return TOO_PRECISE;
        // The value is m * 10^e.
        long e = (long) beforePoint - 1 - last + exponent;
        double v;
        if (e < 0) {
            if (e < -22) return TOO_PRECISE;
            v = (double) m / POW10[(int) -e];
        } else if (e <= 22) {
            v = (double) m * POW10[(int) e];
        } else {
            if (e > 22 + 16) return TOO_PRECISE;
            for (long n = e - 22; n > 0; n--) {
                m *= 10;
                if (m > EXACT_MAX) return TOO_PRECISE;
            }
            v = (double) m * POW10[22];
        }
        out[0] = negative ? -v : v;
        return EXACT;
    }

    static boolean isFloat(StrV s, Meter cost) {
        return decimalFloat(s, new double[1], cost) == EXACT;
    }

    /** parse_f64(s): its value, or null for text that f64(s) would trap on. */
    static Double parseFloatOrNull(StrV s, Meter cost) {
        double[] v = new double[1];
        return decimalFloat(s, v, cost) == EXACT ? v[0] : null;
    }

    /** parse_i64(s): its value, or null for text that i64(s) would trap on. */
    /** parse_i64(s, base): an optional sign, then at least one digit of the base (0-9, a-z, A-Z), as an i64; else null. */
    static Long parseIntOrNull(StrV s, int base, Meter cost) {
        cost.bytes(s.len);
        int i = s.len > 0 && (s.b[0] == '+' || s.b[0] == '-') ? 1 : 0;
        if (i == s.len) return null;
        BigInteger v = BigInteger.ZERO;
        BigInteger r = BigInteger.valueOf(base);
        for (int j = i; j < s.len; j++) {
            int c = s.b[j] & 0xff;
            int d = c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'z' ? c - 'a' + 10 : c >= 'A' && c <= 'Z' ? c - 'A' + 10 : 99;
            if (d >= base) return null;
            v = v.multiply(r).add(BigInteger.valueOf(d));
            if (v.bitLength() > 64) v = BEYOND_128_BITS;
        }
        if (s.b[0] == '-') v = v.negate();
        return PrimKind.I64.fits(v) ? v.longValue() : null;
    }

    static Long parseIntOrNull(StrV s, Meter cost) {
        BigInteger v = decimal(s, cost);
        return v != null && PrimKind.I64.fits(v) ? v.longValue() : null;
    }

    /** The conversion of text to f64: R0009 unless {@link #isFloat}. */
    static double parseFloat(StrV s, Span at, Meter cost) {
        double[] v = new double[1];
        int kind = decimalFloat(s, v, cost);
        if (kind != EXACT) {
            throw cannotConvert(s, " to f64" + (kind == NOT_DECIMAL ? ": not a decimal number"
                : ": too many digits, or too large or small, for an f64 to convert exactly"), at);
        }
        return v[0];
    }

    // =================================================================== UTF-8

    /**
     * The code point that starts at byte i of b[0..n), as (code point << 8) | (valid ? 0x80 : 0) | length. A
     * byte that does not start a well-formed sequence (overlong, a surrogate, past U+10FFFF, or cut short)
     * stands for U+FFFD on its own, so that every byte belongs to exactly one code point.
     */
    static long utf8Next(byte[] b, int n, int i) {
        int b0 = b[i] & 0xFF;
        if (b0 < 0x80) return ((long) b0 << 8) | 0x80 | 1;
        int len;
        int cp;
        int lo = 0x80;
        int hi = 0xBF;
        if (b0 >= 0xC2 && b0 <= 0xDF) {
            len = 2;
            cp = b0 & 0x1F;
        } else if (b0 >= 0xE0 && b0 <= 0xEF) {
            len = 3;
            cp = b0 & 0x0F;
            if (b0 == 0xE0) lo = 0xA0;
            if (b0 == 0xED) hi = 0x9F;
        } else if (b0 >= 0xF0 && b0 <= 0xF4) {
            len = 4;
            cp = b0 & 0x07;
            if (b0 == 0xF0) lo = 0x90;
            if (b0 == 0xF4) hi = 0x8F;
        } else {
            return (0xFFFDL << 8) | 1;
        }
        if (n - i < len) return (0xFFFDL << 8) | 1;
        for (int k = 1; k < len; k++) {
            int c = b[i + k] & 0xFF;
            if (c < (k == 1 ? lo : 0x80) || c > (k == 1 ? hi : 0xBF)) return (0xFFFDL << 8) | 1;
            cp = (cp << 6) | (c & 0x3F);
        }
        return ((long) cp << 8) | 0x80 | len;
    }

    static boolean isUtf8(StrV s, Meter cost) {
        cost.bytes(s.len);
        for (int i = 0; i < s.len; ) {
            long d = utf8Next(s.b, s.len, i);
            if ((d & 0x80) == 0) return false;
            i += (int) (d & 7);
        }
        return true;
    }

    static long charCount(StrV s, Meter cost) {
        cost.bytes(s.len);
        long count = 0;
        for (int i = 0; i < s.len; i += (int) (utf8Next(s.b, s.len, i) & 7)) count++;
        return count;
    }

    /** The code points of s as a list of type t; R0004 if there are more than it holds. */
    static ListV chars(StrV s, Type.ListT t, Span at, Meter cost) {
        cost.slots(t.cap());
        cost.bytes(s.len);
        ListV r = new ListV(new Object[t.cap()], 0);
        for (int i = 0; i < s.len; ) {
            long d = utf8Next(s.b, s.len, i);
            if (r.len == t.cap()) throw new Trap(Code.R0004, at, "chars makes more than " + t.cap() + " code points, the capacity of " + t);
            r.items[r.len++] = d >>> 8;
            i += (int) (d & 7);
        }
        cost.elements(r.len);
        return r;
    }

    /** Appends the UTF-8 encoding of the code point c (of integer type k) to s. */
    static void pushChar(StrV s, long c, PrimKind k, Span at) {
        boolean scalar = !(k.signed && c < 0) && Long.compareUnsigned(c, 0x10FFFF) <= 0 && (c < 0xD800 || c > 0xDFFF);
        if (!scalar) {
            throw new Trap(Code.R0013, at, "push_char needs a Unicode code point from 0 to 1114111 that is not a surrogate "
                + "(55296 to 57343), found " + IntOps.toString(k, c));
        }
        int n = c < 0x80 ? 1 : c < 0x800 ? 2 : c < 0x10000 ? 3 : 4;
        if (s.len + n > s.cap) {
            throw new Trap(Code.R0004, at, "push_char exceeds str capacity " + s.cap + " (length " + s.len + ", appending "
                + n + " bytes)");
        }
        s.room(s.len + n);
        int v = (int) c;
        if (n == 1) {
            s.b[s.len++] = (byte) v;
            return;
        }
        int lead = n == 2 ? 0xC0 : n == 3 ? 0xE0 : 0xF0;
        s.b[s.len++] = (byte) (lead | (v >>> (6 * (n - 1))));
        for (int k2 = n - 2; k2 >= 0; k2--) s.b[s.len++] = (byte) (0x80 | ((v >>> (6 * k2)) & 0x3F));
    }

    /** The code points from..to of s, as a str of the same capacity; R0003 unless 0 <= from <= to <= char_count(s). */
    static StrV sliceChars(StrV s, long from, PrimKind fk, long to, PrimKind tk, Span at, Meter cost) {
        long count = charCount(s, cost);
        if (from < 0 || from > count || to < 0 || to > count || from > to) {
            throw new Trap(Code.R0003, at, "slice_chars " + IntOps.toString(fk, from) + ".." + IntOps.toString(tk, to)
                + " is out of range for " + count + " code points");
        }
        int i = 0;
        int start = 0;
        for (long k = 0; k < to; k++) {
            if (k == from) start = i;
            i += (int) (utf8Next(s.b, s.len, i) & 7);
        }
        if (from == to) start = i;
        cost.bytes(s.cap + (long) i);
        return new StrV(Arrays.copyOfRange(s.b, start, i), i - start, s.cap);
    }

    /** The integer square root of n, an unsigned 64-bit value: the largest r with r * r <= n. */
    // ------------------------------------------------------------------ dates

    /** days_from_date of 0001-01-01 and 9999-12-31: the range of date_from_days. */
    static final long MIN_DAYS = -719162;
    static final long MAX_DAYS = 2932896;

    static boolean dateExists(long y, long m, long d) {
        if (y < 1 || y > 9999 || m < 1 || m > 12 || d < 1) return false;
        boolean leap = y % 4 == 0 && (y % 100 != 0 || y % 400 == 0);
        long days = m == 2 ? (leap ? 29 : 28) : m == 4 || m == 6 || m == 9 || m == 11 ? 30 : 31;
        return d <= days;
    }

    /**
     * Days since 1970-01-01 of a date of the proleptic Gregorian calendar (Howard Hinnant's days_from_civil; the C
     * prelude's is the same for a date that exists).
     */
    static long daysFromDate(long y, long m, long d) {
        y -= m <= 2 ? 1 : 0;
        long era = Math.floorDiv(y, 400);
        long yoe = y - era * 400;
        long doy = (153 * (m > 2 ? m - 3 : m + 9) + 2) / 5 + d - 1;
        long doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
        return era * 146097 + doe - 719468;
    }

    /** The {year, month, day} of a day counted from 1970-01-01 (civil_from_days). */
    static long[] dateFromDays(long z) {
        z += 719468;
        long era = Math.floorDiv(z, 146097);
        long doe = z - era * 146097;
        long yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
        long doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
        long mp = (5 * doy + 2) / 153;
        long d = doy - (153 * mp + 2) / 5 + 1;
        long m = mp < 10 ? mp + 3 : mp - 9;
        return new long[] {yoe + era * 400 + (m <= 2 ? 1 : 0), m, d};
    }

    /** parse_date: the days of a YYYY-MM-DD date that exists, or Long.MIN_VALUE. */
    static long parseDate(StrV s) {
        if (s.len != 10 || s.b[4] != '-' || s.b[7] != '-') return Long.MIN_VALUE;
        long[] parts = new long[3];
        int[][] at = {{0, 4}, {5, 7}, {8, 10}};
        for (int p = 0; p < 3; p++) {
            for (int i = at[p][0]; i < at[p][1]; i++) {
                int c = s.b[i] & 0xFF;
                if (c < '0' || c > '9') return Long.MIN_VALUE;
                parts[p] = parts[p] * 10 + (c - '0');
            }
        }
        if (!dateExists(parts[0], parts[1], parts[2])) return Long.MIN_VALUE;
        return daysFromDate(parts[0], parts[1], parts[2]);
    }

    /** parse_time: the seconds since midnight of HH:MM or HH:MM:SS, or Long.MIN_VALUE. */
    static long parseTime(StrV s) {
        if (s.len != 5 && s.len != 8 || s.b[2] != ':' || s.len == 8 && s.b[5] != ':') return Long.MIN_VALUE;
        long t = 0;
        for (int i = 0; i < s.len; i += 3) {
            int a = s.b[i] & 0xFF;
            int b = s.b[i + 1] & 0xFF;
            if (a < '0' || a > '9' || b < '0' || b > '9') return Long.MIN_VALUE;
            long v = (a - '0') * 10 + (b - '0');
            if (v > (i == 0 ? 23 : 59)) return Long.MIN_VALUE;
            t = t * 60 + v;
        }
        return s.len == 5 ? t * 60 : t;
    }

    /** day_of_year of a day within MIN_DAYS..MAX_DAYS. */
    static long dayOfYear(long z) {
        return z - daysFromDate(dateFromDays(z)[0], 1, 1) + 1;
    }

    /** iso_week of a day within MIN_DAYS..MAX_DAYS: {year, week}, from the Thursday of its week. */
    static long[] isoWeek(long z) {
        long weekday = (Math.floorMod(z, 7L) + 3) % 7 + 1;
        long thursday = z - weekday + 4;
        long y = dateFromDays(thursday)[0];
        return new long[] {y, (thursday - daysFromDate(y, 1, 1)) / 7 + 1};
    }

    static long isqrt(long n) {
        // Digit by digit, two bits at a time, as the C backend does: exact for every u64.
        long rem = n;
        long root = 0;
        long bit = 1L << 62;
        while (Long.compareUnsigned(bit, rem) > 0) bit >>>= 2;
        while (bit != 0) {
            if (Long.compareUnsigned(rem, root + bit) >= 0) {
                rem -= root + bit;
                root = (root >>> 1) + bit;
            } else {
                root >>>= 1;
            }
            bit >>>= 2;
        }
        return root;
    }

    // =================================================================== collections

    /**
     * The order sort uses, defined for every type: numbers by value (-0.0 before 0.0, every NaN after
     * everything else and equal to the others), false before true, strs, arrays and lists element by element
     * (a prefix first), structs field by field, enums by variant and then payload. Values it calls equal
     * cannot be told apart, so every correct sorting algorithm gives the same result. It costs what it compares,
     * as {@link Values#equal} does.
     */
    static int compare(Object a, Object b, Type t, Meter cost) {
        return switch (t) {
            case Type.Prim p -> {
                PrimKind k = p.kind();
                if (k == PrimKind.BOOL) yield Boolean.compare((Boolean) a, (Boolean) b);
                if (k.isFloat) yield Double.compare((Double) a, (Double) b);
                yield Integer.signum(IntOps.compareAny(k, a, b));
            }
            case Type.Str s -> {
                StrV x = (StrV) a;
                StrV y = (StrV) b;
                int k = Arrays.mismatch(x.b, 0, x.len, y.b, 0, y.len);
                if (k < 0) {
                    cost.bytes(x.len);
                    yield 0;
                }
                cost.bytes(k + 1L);
                if (k == x.len || k == y.len) yield Integer.compare(x.len, y.len);
                yield Integer.compare(x.b[k] & 0xFF, y.b[k] & 0xFF);
            }
            case Type.ArrayT _, Type.ListT _, Type.SetT _, Type.DequeT _ ->
                compareAll(items(a), items(b), length(a), length(b), Type.elems(t).get(0), cost);
            case Type.StructT st -> compareFields((StructV) a, (StructV) b, i -> st.decl().fields.get(i).type, cost);
            case Type.MapT mt -> {
                // Entry by entry, key then value; a map that is a prefix of the other first.
                MapV x = (MapV) a;
                MapV y = (MapV) b;
                for (int i = 0; i < x.len && i < y.len; i++) {
                    cost.elements(1);
                    int c = compare(x.keys[i], y.keys[i], mt.key(), cost);
                    if (c == 0) c = compare(x.vals[i], y.vals[i], mt.value(), cost);
                    if (c != 0) yield c;
                }
                yield Integer.compare(x.len, y.len);
            }
            case Type.TupleT tt -> compareFields((StructV) a, (StructV) b, tt.elems()::get, cost);
            case Type.EnumT et -> {
                EnumV x = (EnumV) a;
                EnumV y = (EnumV) b;
                if (x.tag != y.tag) yield x.tag < y.tag ? -1 : 1;
                Variant v = et.decl().variants.get(x.tag);
                for (int i = 0; i < v.payload.size(); i++) {
                    cost.elements(1);
                    int c = compare(x.payload[i], y.payload[i], v.payload.get(i), cost);
                    if (c != 0) yield c;
                }
                yield 0;
            }
            default -> throw new IllegalStateException();
        };
    }

    /** Two structs or tuples, field by field, the i-th of type {@code type.apply(i)}. */
    private static int compareFields(StructV a, StructV b, java.util.function.IntFunction<Type> type, Meter cost) {
        for (int i = 0; i < a.fields.length; i++) {
            cost.elements(1);
            int c = compare(a.fields[i], b.fields[i], type.apply(i), cost);
            if (c != 0) return c;
        }
        return 0;
    }

    private static int compareAll(Object[] x, Object[] y, int xn, int yn, Type elem, Meter cost) {
        for (int i = 0; i < Math.min(xn, yn); i++) {
            cost.elements(1);
            int c = compare(x[i], y[i], elem, cost);
            if (c != 0) return c;
        }
        return Integer.compare(xn, yn);
    }

    /**
     * Sorts a str's bytes, or a list's or an array's elements, in {@link #compare} order. Elements go through
     * {@link #mergeSort}, whose comparisons, and so its cost, are ALang's own on every JVM.
     */
    static void sort(Object xs, Type t, Meter cost) {
        switch (xs) {
            case StrV s -> {
                // Bytes sort as unsigned numbers.
                cost.bytes(4L * s.len);
                for (int i = 0; i < s.len; i++) s.b[i] ^= (byte) 0x80;
                Arrays.sort(s.b, 0, s.len);
                for (int i = 0; i < s.len; i++) s.b[i] ^= (byte) 0x80;
            }
            case ListV l -> mergeSort(l.items, l.len, ((Type.ListT) t).elem(), cost);
            default -> mergeSort(((ArrV) xs).items, ((ArrV) xs).items.length, ((Type.ArrayT) t).elem(), cost);
        }
    }

    /**
     * A stable merge sort of a[0..n): each comparison costs {@link Meter#COMPARISON} and what {@link #compare}
     * costs; a half already in order after the other is not merged, so sorted input takes n comparisons.
     */
    private static void mergeSort(Object[] a, int n, Type elem, Meter cost) {
        if (n < 2) return;
        cost.slots(n);
        sortRange(a, new Object[n], 0, n, elem, cost);
    }

    private static void sortRange(Object[] a, Object[] buf, int lo, int hi, Type elem, Meter cost) {
        if (hi - lo < 2) return;
        int mid = (lo + hi) >>> 1;
        sortRange(a, buf, lo, mid, elem, cost);
        sortRange(a, buf, mid, hi, elem, cost);
        cost.units(Meter.COMPARISON);
        if (compare(a[mid - 1], a[mid], elem, cost) <= 0) return;
        cost.slots(mid - lo);
        System.arraycopy(a, lo, buf, lo, mid - lo);
        int i = lo;
        int j = mid;
        int k = lo;
        while (i < mid && j < hi) {
            cost.units(Meter.COMPARISON);
            // Equal elements keep their order: the left one first.
            a[k++] = compare(a[j], buf[i], elem, cost) < 0 ? a[j++] : buf[i++];
        }
        while (i < mid) a[k++] = buf[i++];
    }

    static void reverse(Object xs, Meter cost) {
        cost.units(switch (xs) {
            case StrV s -> s.len;
            case ListV l -> l.len;
            default -> ((ArrV) xs).items.length;
        });
        switch (xs) {
            case StrV s -> {
                for (int i = 0, j = s.len - 1; i < j; i++, j--) {
                    byte x = s.b[i];
                    s.b[i] = s.b[j];
                    s.b[j] = x;
                }
            }
            case ListV l -> reverse(l.items, l.len);
            default -> reverse(((ArrV) xs).items, ((ArrV) xs).items.length);
        }
    }

    private static void reverse(Object[] items, int n) {
        for (int i = 0, j = n - 1; i < j; i++, j--) {
            Object x = items[i];
            items[i] = items[j];
            items[j] = x;
        }
    }

    /** Inserts v at position i: R0003 unless 0 <= i <= len, then R0004 if there is no room. */
    static void insert(Object xs, long i, PrimKind ik, Object v, Span at, Meter cost) {
        boolean str = xs instanceof StrV;
        int len = str ? ((StrV) xs).len : ((ListV) xs).len;
        int cap = str ? ((StrV) xs).cap : ((ListV) xs).items.length;
        if (!within(i, len)) {
            throw new Trap(Code.R0003, at, "insert position " + IntOps.toString(ik, i) + " is out of range for length " + len);
        }
        if (len == cap) {
            throw new Trap(Code.R0004, at, "insert into a full " + (str ? "str" : "list") + " (capacity " + cap + ")",
                TrapHints.insertFull("list"));
        }
        int at0 = (int) i;
        cost.slots(len - at0);
        if (xs instanceof StrV s) {
            s.room(len + 1);
            System.arraycopy(s.b, at0, s.b, at0 + 1, len - at0);
            s.b[at0] = (byte) (long) (Long) v;
            s.len++;
        } else {
            ListV l = (ListV) xs;
            System.arraycopy(l.items, at0, l.items, at0 + 1, len - at0);
            l.items[at0] = v;
            l.len++;
        }
    }

    /** Removes and returns the element at position i: R0003 unless 0 <= i < len. */
    static Object remove(Object xs, long i, PrimKind ik, Span at, Meter cost) {
        boolean str = xs instanceof StrV;
        int len = str ? ((StrV) xs).len : ((ListV) xs).len;
        if (!within(i, len) || i == len) {
            throw new Trap(Code.R0003, at, "index " + IntOps.toString(ik, i) + " is out of bounds for length " + len);
        }
        int at0 = (int) i;
        cost.slots(len - at0);
        if (xs instanceof StrV s) {
            long v = s.b[at0] & 0xFF;
            System.arraycopy(s.b, at0 + 1, s.b, at0, len - at0 - 1);
            s.len--;
            return v;
        }
        ListV l = (ListV) xs;
        Object v = l.items[at0];
        System.arraycopy(l.items, at0 + 1, l.items, at0, len - at0 - 1);
        l.items[--l.len] = null;
        return v;
    }

    // =================================================================== maps and sets

    /**
     * The position of k among keys[0..len), which are in order: its index, or -(where it would go) - 1. A binary
     * search: each key it compares with costs an element and what {@link #compare} costs.
     */
    static int find(Object[] keys, int len, Object k, Type kt, Meter cost) {
        int lo = 0;
        int hi = len - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            cost.elements(1);
            int c = compare(keys[mid], k, kt, cost);
            if (c < 0) lo = mid + 1;
            else if (c > 0) hi = mid - 1;
            else return mid;
        }
        return -lo - 1;
    }

    private static byte[] keyText(Object k, Type kt) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Format.format(ByteSink.of(out), k, kt, true);
        return out.toByteArray();
    }

    /** m[k]: R0003 if the map has no key k. */
    static Object mapGet(MapV m, Object k, Type kt, Span at, Meter cost) {
        return m.vals[mapIndex(m, k, kt, at, cost)];
    }

    /** The position of key k in the map, where m[k] is: R0003 if the map has no key k. */
    static int mapIndex(MapV m, Object k, Type kt, Span at, Meter cost) {
        int i = find(m.keys, m.len, k, kt, cost);
        if (i < 0) {
            ByteArrayOutputStream msg = new ByteArrayOutputStream();
            msg.writeBytes("key ".getBytes(StandardCharsets.UTF_8));
            msg.writeBytes(keyText(k, kt));
            msg.writeBytes(" is not in the map".getBytes(StandardCharsets.UTF_8));
            throw new Trap(Code.R0003, at, msg.toByteArray(), TrapHints.missingKey());
        }
        return i;
    }

    /** m[k] = v, or insert(mut m, k, v): replaces the value of k, or adds k in its place; R0004 if that does not fit. */
    static void mapPut(MapV m, Object k, Object v, Type kt, Span at, Meter cost) {
        int i = find(m.keys, m.len, k, kt, cost);
        if (i >= 0) {
            m.vals[i] = v;
            return;
        }
        if (m.len == m.keys.length) {
            throw new Trap(Code.R0004, at, "insert into a full map (capacity " + m.keys.length + ")", TrapHints.insertFull("map"));
        }
        int at0 = -i - 1;
        cost.slots(2L * (m.len - at0));
        System.arraycopy(m.keys, at0, m.keys, at0 + 1, m.len - at0);
        System.arraycopy(m.vals, at0, m.vals, at0 + 1, m.len - at0);
        m.keys[at0] = k;
        m.vals[at0] = v;
        m.len++;
    }

    /** remove(mut m, k): whether k was there. */
    static boolean mapRemove(MapV m, Object k, Type kt, Meter cost) {
        int i = find(m.keys, m.len, k, kt, cost);
        if (i < 0) return false;
        cost.slots(2L * (m.len - i));
        System.arraycopy(m.keys, i + 1, m.keys, i, m.len - i - 1);
        System.arraycopy(m.vals, i + 1, m.vals, i, m.len - i - 1);
        m.len--;
        m.keys[m.len] = null;
        m.vals[m.len] = null;
        return true;
    }

    /** insert(mut s, x): adds x in its place unless it is there; R0004 if that does not fit. */
    static void setInsert(ListV s, Object x, Type t, Span at, Meter cost) {
        int i = find(s.items, s.len, x, t, cost);
        if (i >= 0) return;
        if (s.len == s.items.length) {
            throw new Trap(Code.R0004, at, "insert into a full set (capacity " + s.items.length + ")", TrapHints.insertFull("set"));
        }
        int at0 = -i - 1;
        cost.slots(s.len - at0);
        System.arraycopy(s.items, at0, s.items, at0 + 1, s.len - at0);
        s.items[at0] = x;
        s.len++;
    }

    /**
     * swap(mut xs, i, j): exchanges two elements of a list or array, or bytes of a str; traps (R0003) unless both
     * positions are below its length, i first.
     */
    static void swap(Object xs, long i, PrimKind ik, long j, PrimKind jk, Span at, Meter cost) {
        int len = length(xs);
        if (!within(i, len) || i == len) {
            throw new Trap(Code.R0003, at, "index " + IntOps.toString(ik, i) + " is out of bounds for length " + len);
        }
        if (!within(j, len) || j == len) {
            throw new Trap(Code.R0003, at, "index " + IntOps.toString(jk, j) + " is out of bounds for length " + len);
        }
        cost.elements(1);
        exchange(xs, (int) i, (int) j);
    }

    /**
     * union, intersection, difference or symmetric_difference of two sets of the same element type, merged in order into a new set of
     * the type st (that of a). Every value is a copy. Traps (R0004) when a union or symmetric difference does not fit.
     */
    static ListV setOp(Builtin op, ListV a, ListV b, Type.SetT st, Span at, Meter cost) {
        Type t = st.elem();
        cost.slots(st.cap());
        Object[] out = new Object[st.cap()];
        int n = 0;
        int i = 0;
        int j = 0;
        boolean both = op == Builtin.UNION || op == Builtin.SYMMETRIC_DIFFERENCE;
        while (i < a.len || both && j < b.len) {
            cost.elements(1);
            int c = i == a.len ? 1 : j == b.len ? -1 : compare(a.items[i], b.items[j], t, cost);
            Object x = c <= 0 ? a.items[i] : b.items[j];
            boolean keep = switch (op) {
                case UNION -> true;
                case INTERSECTION -> c == 0;
                case SYMMETRIC_DIFFERENCE -> c != 0;
                default -> c < 0;
            };
            if (c <= 0) i++;
            if (c >= 0) j++;
            if (!keep) continue;
            if (n == out.length) throw new Trap(Code.R0004, at, op.name + " exceeds set capacity " + st.cap());
            out[n++] = Values.copy(x, cost);
        }
        return new ListV(out, n);
    }

    static boolean setRemove(ListV s, Object x, Type t, Meter cost) {
        int i = find(s.items, s.len, x, t, cost);
        if (i < 0) return false;
        cost.slots(s.len - i);
        System.arraycopy(s.items, i + 1, s.items, i, s.len - i - 1);
        s.items[--s.len] = null;
        return true;
    }

    // =================================================================== helpers

    /** The text of a primitive value, as print shows it. */
    private static String text(Object v, Type t) {
        PrimKind k = Type.kind(t);
        if (k.isFloat) return Format.formatFloat((Double) v);
        return IntOps.toStringAny(k, v);
    }
}
