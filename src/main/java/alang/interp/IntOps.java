package alang.interp;

import alang.ast.Ast.BinOp;
import alang.diag.*;
import alang.types.PrimKind;
import java.math.BigInteger;

/**
 * Checked integer arithmetic for every integer width. Values are carried in a long:
 * signed kinds sign-extended, u8..u32 zero-extended, u64 as its raw bit pattern.
 */
final class IntOps {
    private IntOps() {}

    private static final double TWO_63 = 9.223372036854775808E18;
    private static final double TWO_64 = 1.8446744073709551616E19;
    private static final BigInteger TWO_64_BIG = BigInteger.ONE.shiftLeft(64);

    static Trap overflow(Span at, PrimKind k, String op) {
        return overflow(at, k, op, TrapHints.overflow(op, k));
    }

    private static Trap overflow(Span at, PrimKind k, String op, String hint) {
        return new Trap(Code.R0001, at, "integer overflow: result of `" + op + "` does not fit in " + k.name, hint);
    }

    private static long min(PrimKind k) {
        return k.signed ? -(1L << (k.bits - 1)) : 0;
    }

    private static long max(PrimKind k) {
        return k.signed ? (1L << (k.bits - 1)) - 1 : (1L << k.bits) - 1;
    }

    private static long range(PrimKind k, long r, Span at, String op) {
        if (r < min(k) || r > max(k)) throw overflow(at, k, op);
        return r;
    }

    static long add(PrimKind k, long a, long b, Span at) {
        long r = a + b;
        if (addOverflows(k, a, b, r)) throw overflow(at, k, "+");
        return r;
    }

    static long sub(PrimKind k, long a, long b, Span at) {
        long r = a - b;
        if (subOverflows(k, a, b, r)) throw overflow(at, k, "-");
        return r;
    }

    static long mul(PrimKind k, long a, long b, Span at) {
        long r = a * b;
        if (mulOverflows(k, a, b, r)) throw overflow(at, k, "*");
        return r;
    }

    /*
     * Whether a op b, whose 64-bit result is r (a + b, a - b or a * b in long arithmetic), lies outside k. For the
     * kinds narrower than 64 bits the exact result is r, or for a u32 product that does not fit a long, a negative
     * r; either way it is out of range exactly when r is.
     */
    static boolean addOverflows(PrimKind k, long a, long b, long r) {
        return switch (k) {
            case I64 -> ((a ^ r) & (b ^ r)) < 0;
            case U64 -> Long.compareUnsigned(r, a) < 0;
            default -> r < min(k) || r > max(k);
        };
    }

    static boolean subOverflows(PrimKind k, long a, long b, long r) {
        return switch (k) {
            case I64 -> ((a ^ b) & (a ^ r)) < 0;
            case U64 -> Long.compareUnsigned(a, b) < 0;
            default -> r < min(k) || r > max(k);
        };
    }

    static boolean mulOverflows(PrimKind k, long a, long b, long r) {
        return switch (k) {
            case I64 -> {
                long hi = Math.multiplyHigh(a, b);
                yield (hi != 0 || r < 0) && (hi != -1 || r >= 0);
            }
            case U64 -> Math.unsignedMultiplyHigh(a, b) != 0;
            default -> r < min(k) || r > max(k);
        };
    }

    /** The smallest and the largest value of an integer kind, as carried in a long (u64's maximum is all ones). */
    static long minValue(PrimKind k) {
        return min(k);
    }

    static long maxValue(PrimKind k) {
        return k == PrimKind.U64 ? -1L : max(k);
    }

    static long div(PrimKind k, long a, long b, Span at) {
        if (b == 0) throw new Trap(Code.R0002, at, "division by zero", TrapHints.divisionByZero(null));
        if (k == PrimKind.U64) return Long.divideUnsigned(a, b);
        // range() never fails for i64, whose only overflow is MIN / -1.
        if (k == PrimKind.I64 && a == Long.MIN_VALUE && b == -1) throw overflow(at, k, "/");
        return range(k, a / b, at, "/");
    }

    static long rem(PrimKind k, long a, long b, Span at) {
        if (b == 0) throw new Trap(Code.R0002, at, "remainder by zero", TrapHints.divisionByZero(null));
        if (k == PrimKind.U64) return Long.remainderUnsigned(a, b);
        if (b == -1) return 0;
        return a % b;
    }

    /**
     * -a. Of a signed kind only the minimum has no negation: its trap names `-`, as the C backend's does, with a
     * hint of its own rather than subtraction's. Of an unsigned kind, which the checker refuses, only 0 has one.
     */
    static long neg(PrimKind k, long a, Span at) {
        if (k.signed && a == min(k)) throw overflow(at, k, "-", TrapHints.negation(k));
        if (k == PrimKind.U64 && a != 0) throw overflow(at, k, "-");
        return range(k, -a, at, "-");
    }

    /** |a| for a signed kind. Only the minimum has no absolute value; its trap names `abs`, not `-`. */
    static long abs(PrimKind k, long a, Span at) {
        if (a == min(k)) throw overflow(at, k, "abs");
        return a < 0 ? -a : a;
    }

    static long bnot(PrimKind k, long a) {
        if (k.signed || k == PrimKind.U64) return ~a;
        return ~a & max(k);
    }

    /** The low k.bits bits of r, as a value of k. */
    static long truncate(PrimKind k, long r) {
        if (k.bits == 64) return r;
        if (k.signed) return (r << (64 - k.bits)) >> (64 - k.bits);
        return r & max(k);
    }

    private static int shiftAmount(PrimKind k, PrimKind amountKind, long n, Span at) {
        boolean negative = amountKind != PrimKind.U64 && n < 0;
        if (negative || Long.compareUnsigned(n, k.bits) >= 0) {
            throw new Trap(Code.R0012, at, "shift amount " + (amountKind == PrimKind.U64 ? Long.toUnsignedString(n) : n)
                + " is out of range for " + k.name + " (must be 0.." + (k.bits - 1) + ")");
        }
        return (int) n;
    }

    static long shl(PrimKind k, PrimKind amountKind, long a, long n, Span at) {
        return truncate(k, a << shiftAmount(k, amountKind, n, at));
    }

    static long shr(PrimKind k, PrimKind amountKind, long a, long n, Span at) {
        int s = shiftAmount(k, amountKind, n, at);
        return k.signed ? a >> s : a >>> s;
    }

    static int compare(PrimKind k, long a, long b) {
        return k == PrimKind.U64 ? Long.compareUnsigned(a, b) : Long.compare(a, b);
    }

    static String toString(PrimKind k, long v) {
        return k == PrimKind.U64 ? Long.toUnsignedString(v) : Long.toString(v);
    }

    static BigInteger toBig(PrimKind k, long v) {
        BigInteger b = BigInteger.valueOf(v);
        return k == PrimKind.U64 && v < 0 ? b.add(TWO_64_BIG) : b;
    }

    /** Integer to integer conversion with a range check. */
    static long convertInt(PrimKind from, PrimKind to, long v, Span at) {
        boolean ok;
        if (from == PrimKind.U64 && v < 0) {
            ok = to == PrimKind.U64;
        } else if (to == PrimKind.U64) {
            ok = v >= 0;
        } else {
            ok = v >= min(to) && v <= max(to);
        }
        if (!ok) throw new Trap(Code.R0009, at, "value " + toString(from, v) + " does not fit in " + to.name);
        return v;
    }

    /*
     * u64 values >= 2^63 are halved with a sticky low bit, converted (correctly rounded,
     * round-to-nearest-even), then doubled exactly. This is the same sequence C compilers
     * emit for (double)uint64_t, so both backends round identically.
     */
    static double toDouble(PrimKind from, long v) {
        if (from == PrimKind.U64 && v < 0) return (double) ((v >>> 1) | (v & 1)) * 2.0;
        return (double) v;
    }

    static float toFloat(PrimKind from, long v) {
        if (from == PrimKind.U64 && v < 0) return (float) ((v >>> 1) | (v & 1)) * 2.0f;
        return (float) v;
    }

    /** Float to integer conversion: truncates toward zero; traps on NaN or out of range. */
    static long fromDouble(double d, PrimKind to, Span at) {
        if (Double.isNaN(d)) throw new Trap(Code.R0009, at, "cannot convert NaN to " + to.name);
        double t = d < 0 ? Math.ceil(d) : Math.floor(d);
        boolean ok;
        if (to == PrimKind.I64) ok = t >= -TWO_63 && t < TWO_63;
        else if (to == PrimKind.U64) ok = t >= 0 && t < TWO_64;
        else ok = t >= min(to) && t <= max(to);
        if (!ok) throw new Trap(Code.R0009, at, "value " + Format.formatFloat(d) + " does not fit in " + to.name);
        if (to == PrimKind.U64 && t >= TWO_63) return (long) (t - TWO_63) + Long.MIN_VALUE;
        return (long) t;
    }

    // ------------------------------------------------------------------ i128 and u128, carried as BigIntegers

    private static final BigInteger TWO_128 = BigInteger.ONE.shiftLeft(128);
    private static final BigInteger MASK_128 = TWO_128.subtract(BigInteger.ONE);

    /** The value of an integer of kind {@code k} as a BigInteger: a long of a narrower kind, or itself. */
    static BigInteger big(PrimKind k, Object v) {
        return v instanceof BigInteger b ? b : toBig(k, (Long) v);
    }

    /** {@code v}, which fits in {@code k}, as the interpreter carries a value of k. */
    static Object of(PrimKind k, BigInteger v) {
        return k.wide() ? v : (Object) v.longValue();
    }

    private static BigInteger fit(PrimKind k, BigInteger r, Span at, String op) {
        if (!k.fits(r)) throw overflow(at, k, op);
        return r;
    }

    /** The low 128 bits of r, as a value of k. */
    private static BigInteger wrap(PrimKind k, BigInteger r) {
        BigInteger low = r.and(MASK_128);
        return k.signed && low.testBit(127) ? low.subtract(TWO_128) : low;
    }

    /** a op b for an i128 or u128; a division by zero is checked by the caller. */
    static BigInteger wide(BinOp op, PrimKind k, PrimKind amountKind, BigInteger a, Object right, Span at) {
        if (op == BinOp.SHL || op == BinOp.SHR) {
            BigInteger n = big(amountKind, right);
            if (n.signum() < 0 || n.compareTo(BigInteger.valueOf(k.bits)) >= 0) {
                throw new Trap(Code.R0012, at, "shift amount " + n + " is out of range for " + k.name + " (must be 0.."
                    + (k.bits - 1) + ")");
            }
            int s = n.intValue();
            return op == BinOp.SHL ? wrap(k, a.shiftLeft(s)) : a.shiftRight(s);
        }
        BigInteger b = (BigInteger) right;
        return switch (op) {
            case ADD -> fit(k, a.add(b), at, "+");
            case SUB -> fit(k, a.subtract(b), at, "-");
            case MUL -> fit(k, a.multiply(b), at, "*");
            // Toward zero, the remainder with the sign of a: as C's / and %.
            case DIV -> fit(k, a.divide(b), at, "/");
            case MOD -> a.remainder(b);
            case BAND -> a.and(b);
            case BOR -> a.or(b);
            case BXOR -> a.xor(b);
            default -> throw new IllegalStateException(op.name());
        };
    }

    static BigInteger negWide(PrimKind k, BigInteger a, Span at) {
        if (k.signed && a.equals(k.min())) throw overflow(at, k, "-", TrapHints.negation(k));
        return fit(k, a.negate(), at, "-");
    }

    static BigInteger bnotWide(PrimKind k, BigInteger a) {
        return k.signed ? a.not() : MASK_128.xor(a);
    }

    /** Compares two integers of kind k, whichever way they are carried. */
    static int compareAny(PrimKind k, Object a, Object b) {
        if (a instanceof Long x && b instanceof Long y) return compare(k, x, y);
        return big(k, a).compareTo(big(k, b));
    }

    static String toStringAny(PrimKind k, Object v) {
        return v instanceof BigInteger b ? b.toString() : toString(k, (Long) v);
    }

    /** Integer to integer conversion with a range check, either side an i128 or u128. */
    static Object convertAny(PrimKind from, PrimKind to, Object v, Span at) {
        if (!from.wide() && !to.wide()) return convertInt(from, to, (Long) v, at);
        BigInteger b = big(from, v);
        if (!to.fits(b)) throw new Trap(Code.R0009, at, "value " + b + " does not fit in " + to.name);
        return of(to, b);
    }

    /** Float to i128 or u128: truncates toward zero; traps on NaN or out of range. */
    static BigInteger fromDoubleWide(double d, PrimKind to, Span at) {
        if (Double.isNaN(d) || Double.isInfinite(d)) {
            throw new Trap(Code.R0009, at, Double.isNaN(d) ? "cannot convert NaN to " + to.name
                : "value " + Format.formatFloat(d) + " does not fit in " + to.name);
        }
        BigInteger t = new java.math.BigDecimal(d).toBigInteger();
        if (!to.fits(t)) throw new Trap(Code.R0009, at, "value " + Format.formatFloat(d) + " does not fit in " + to.name);
        return t;
    }
}
