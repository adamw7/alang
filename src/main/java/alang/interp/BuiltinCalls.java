package alang.interp;

import alang.ast.Ast.*;
import alang.ast.Builtin;
import alang.diag.*;
import alang.interp.Values.*;
import alang.types.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static alang.interp.Stdlib.items;
import static alang.interp.Stdlib.length;

/**
 * What each builtin ({@link Builtin}) does when it is called: part of the {@link Interpreter}, which calls
 * {@link #runBuiltin} for every call of a builtin, and which this calls back to evaluate arguments, reach places and
 * charge the meter.
 *
 * <p>A builtin is implemented once in each backend, in a class of this name: {@code alang.check.BuiltinCalls}
 * checks its arguments and gives its type, this runs it, and {@code alang.cgen.BuiltinCalls} compiles it to C (with
 * its helpers in prelude.c). The name, signature, documentation and purity are the {@link Builtin} constant's.
 * BuiltinsTest fails when one of the three lacks a builtin, and CBackendTest runs both backends on each.
 */
final class BuiltinCalls {
    private final Interpreter interp;

    BuiltinCalls(Interpreter interp) {
        this.interp = interp;
    }

    /** z, a number of days that date_from_days, format_date or add_months (the builtin c) takes, or a trap (R0013). */
    static long days(Call c, long z) {
        if (z < Stdlib.MIN_DAYS || z > Stdlib.MAX_DAYS) {
            throw new Trap(Code.R0013, c.span, c.builtin.name + "() needs " + Stdlib.MIN_DAYS + " to " + Stdlib.MAX_DAYS
                + " days, the years 1 to 9999, found " + z);
        }
        return z;
    }

    /** The length of xs, an array or list given to the builtin c, after a trap (R0013) if it is empty. */
    static int nonEmpty(Call c, Object xs) {
        int n = length(xs);
        if (n == 0) throw new Trap(Code.R0013, c.span, c.builtin.name + "() of an empty " + (xs instanceof ListV ? "list" : "array"));
        return n;
    }

    /** A text of secret_eq or hmac_sha256: a str, or the str in a Secret<str[N]>. */
    static StrV secretText(Object v) {
        return (StrV) (v instanceof StructV s ? s.fields[0] : v);
    }

    /** The value of argument i of a builtin call. */
    Object arg(Call c, int i, Object[] slots) {
        return interp.eval(c.args.get(i).expr(), slots);
    }

    long num(Call c, int i, Object[] slots) {
        return (Long) arg(c, i, slots);
    }

    /**
     * Whether the integer {@code v} of kind {@code k} is between 0 and {@code max}; a u64 above 2^63 is negative
     * as a long, and so out of range too.
     */
    static boolean inRange(PrimKind k, long v, long max) {
        return v >= 0 && v <= max;
    }

    /** The base of to_base or parse_i64, 2 to 36; traps (R0013) otherwise. */
    static int radix(Call c, Type t, long base) {
        PrimKind k = Type.kind(t);
        if (!inRange(k, base, 36) || base < 2) {
            throw new Trap(Code.R0013, c.span, c.name + "() needs a base of 2 to 36, found " + IntOps.toString(k, base));
        }
        return (int) base;
    }

    /** The compiled pattern of a regular expression builtin, with captures for re_captures; traps (R0013) if it is not valid. */
    Regex.Program regex(Call c, StrV p) {
        try {
            interp.meter.bytes(p.len);
            return Regex.compile(p.b, p.len, c.builtin == Builtin.RE_CAPTURES);
        } catch (Regex.BadPattern e) {
            throw new Trap(Code.R0013, c.span, c.name + "() pattern is not valid: " + e.getMessage() + " at byte " + e.at);
        }
    }

    /** Traps (R0013) unless t, seconds since 1970-01-01T00:00:00Z, is in the years 1 to 9999. */
    static void seconds(Call c, long t) {
        if (t < Codecs.MIN_SECONDS || t > Codecs.MAX_SECONDS) {
            throw new Trap(Code.R0013, c.span, c.name + "() needs " + Codecs.MIN_SECONDS + " to " + Codecs.MAX_SECONDS
                + " seconds, the years 1 to 9999, found " + t);
        }
    }

    /** The time zone named by the str zone, or -1; its lookup and the transitions and rules it reads cost what they read. */
    int zone(Call c, StrV zone) {
        interp.meter.bytes(zone.len);
        int z = TimeZones.find(zone.b, zone.len);
        if (z >= 0) interp.meter.elements(1 + TimeZones.size(z));
        return z;
    }

    /** {@link Regex#run}, trapping (R0013) if a pattern with backreferences backtracks past its limit. */
    static long regexRun(Call c, Regex.Program prog, StrV s, boolean whole, int begin, int noEmptyAt, Meter meter) {
        try {
            return Regex.run(prog, s.b, s.len, whole, begin, noEmptyAt, meter);
        } catch (Regex.Backtracking e) {
            throw new Trap(Code.R0013, c.span, c.name + "() pattern " + e.getMessage());
        }
    }

    /** The position from of re_find and re_captures in the str s; traps (R0003) unless 0 <= from <= len(s). */
    static int regexFrom(Call c, Object from, StrV s) {
        long f = (Long) from;
        PrimKind fk = Type.kind(c.args.get(2).expr().type);
        if (!Stdlib.within(f, s.len) || fk == PrimKind.U64 && f < 0) {
            throw new Trap(Code.R0003, c.span, c.name + " start " + IntOps.toString(fk, f) + " is out of range for length " + s.len);
        }
        return (int) f;
    }

    /** Writes n bytes of src at need in out, as many as fit, and returns need + n: the length of all the text. */
    static long put(byte[] out, long need, byte[] src, int from, int n) {
        for (int i = 0; i < n && need + i < out.length; i++) out[(int) need + i] = src[from + i];
        return need + n;
    }

    /*
     * The builtins are run by one switch, cut into six methods (runBuiltin to runBuiltin6) that each pass on what they
     * do not run: HotSpot compiles no method over 8000 bytes of bytecode, so as one method the loops in it would run
     * interpreted, many times slower than the steps they are charged assume (see MeterTest).
     */
    Object runBuiltin(Call c, Object[] slots) {
        List<Arg> args = c.args;
        return switch (c.builtin) {
            case PRINT -> {
                // Every argument is evaluated before anything is written, so a trap prints nothing; and the line is
                // written whole before the budget applies to its cost.
                Object[] values = new Object[args.size()];
                for (int i = 0; i < values.length; i++) values[i] = interp.eval(args.get(i).expr(), slots);
                interp.meter.hold();
                for (int i = 0; i < values.length; i++) Format.format(interp.printSink, values[i], args.get(i).expr().type, false, interp.meter);
                interp.printSink.write('\n');
                interp.printSink.drain();
                interp.meter.release();
                yield null;
            }
            case LEN -> (long) length(interp.evalRead(args.get(0).expr(), slots));
            case CAP -> {
                // The capacity is the type's, but the argument is evaluated all the same, as every argument is: cap(xs[9])
                // traps on a bad index, and cap(m[k]) on a missing key, in both backends.
                interp.eval(args.get(0).expr(), slots);
                yield (long) Type.capacity(args.get(0).expr().type);
            }
            case PUSH -> {
                Object container = interp.ref(args.get(0).expr(), slots).get();
                Type elem = Type.elementOf(args.get(0).expr().type);
                Object v = Values.coerce(interp.owned(args.get(1).expr(), slots), elem, interp.meter);
                if (container instanceof DequeV d) {
                    if (d.len == d.items.length) {
                        throw new Trap(Code.R0004, c.span, "push to a full deque (capacity " + d.items.length + ")",
                            TrapHints.pushFull(interp.text(args.get(0).expr().span)));
                    }
                    d.items[d.slot(d.len++)] = v;
                } else if (container instanceof ListV l) {
                    if (l.len == l.items.length) {
                        throw new Trap(Code.R0004, c.span, "push to a full list (capacity " + l.items.length + ")",
                            TrapHints.pushFull(interp.text(args.get(0).expr().span)));
                    }
                    l.items[l.len++] = v;
                } else {
                    StrV s = (StrV) container;
                    if (s.len == s.b.length) {
                        throw new Trap(Code.R0004, c.span, "push to a full str (capacity " + s.b.length + ")",
                            TrapHints.pushFull(interp.text(args.get(0).expr().span)));
                    }
                    s.b[s.len++] = (byte) (long) (Long) v;
                }
                yield null;
            }
            case PUSH_FRONT -> {
                DequeV d = (DequeV) interp.ref(args.get(0).expr(), slots).get();
                Object v = Values.coerce(interp.owned(args.get(1).expr(), slots), Type.elementOf(args.get(0).expr().type), interp.meter);
                if (d.len == d.items.length) {
                    throw new Trap(Code.R0004, c.span, "push_front to a full deque (capacity " + d.items.length + ")",
                        TrapHints.pushFull(interp.text(args.get(0).expr().span)));
                }
                d.head = d.head == 0 ? d.items.length - 1 : d.head - 1;
                d.items[d.head] = v;
                d.len++;
                yield null;
            }
            case POP -> {
                Object container = interp.ref(args.get(0).expr(), slots).get();
                if (container instanceof DequeV d) {
                    if (d.len == 0) {
                        throw new Trap(Code.R0012, c.span, "pop from an empty deque",
                            TrapHints.emptyPop("pop", interp.text(args.get(0).expr().span)));
                    }
                    int at = d.slot(--d.len);
                    Object v = d.items[at];
                    d.items[at] = null;
                    yield v;
                }
                if (container instanceof ListV l) {
                    if (l.len == 0) {
                        throw new Trap(Code.R0012, c.span, "pop from an empty list",
                            TrapHints.emptyPop("pop", interp.text(args.get(0).expr().span)));
                    }
                    Object v = l.items[--l.len];
                    l.items[l.len] = null;
                    yield v;
                }
                StrV s = (StrV) container;
                if (s.len == 0) {
                    throw new Trap(Code.R0012, c.span, "pop from an empty str",
                        TrapHints.emptyPop("pop", interp.text(args.get(0).expr().span)));
                }
                yield (long) (s.b[--s.len] & 0xFF);
            }
            case CLEAR -> {
                Object container = interp.ref(args.get(0).expr(), slots).get();
                if (container instanceof MapV m) {
                    interp.meter.slots(2L * m.keys.length);
                    Arrays.fill(m.keys, null);
                    Arrays.fill(m.vals, null);
                    m.len = 0;
                } else if (container instanceof ListV l) {
                    interp.meter.slots(l.items.length);
                    Arrays.fill(l.items, null);
                    l.len = 0;
                } else if (container instanceof DequeV d) {
                    interp.meter.slots(d.items.length);
                    Arrays.fill(d.items, null);
                    d.head = 0;
                    d.len = 0;
                } else {
                    ((StrV) container).len = 0;
                }
                yield null;
            }
            case APPEND -> {
                Interpreter.Ref target = interp.ref(args.get(0).expr(), slots);
                Object[] values = new Object[args.size()];
                for (int i = 1; i < values.length; i++) values[i] = interp.eval(args.get(i).expr(), slots);
                StrV s = (StrV) target.get();
                for (int i = 1; i < values.length; i++) {
                    // The text goes straight into the spare capacity; only its length is kept beyond that.
                    Interpreter.StrSink part = new Interpreter.StrSink(s.b, s.len);
                    Format.format(part, values[i], args.get(i).expr().type, false, interp.meter);
                    if (part.count > s.b.length - s.len) {
                        throw new Trap(Code.R0004, c.span, "append exceeds str capacity " + s.b.length
                            + " (length " + s.len + ", appending " + part.count + " bytes)",
                            TrapHints.appendFull(interp.text(args.get(0).expr().span)));
                    }
                    s.len += (int) part.count;
                }
                yield null;
            }
            case ABS -> {
                Object v = interp.eval(args.get(0).expr(), slots);
                Type t = c.type;
                if (Type.isFloat(t)) yield Math.abs((Double) v);
                if (v instanceof java.math.BigInteger x) {
                    PrimKind k = Type.kind(t);
                    if (x.equals(k.min()) && k.signed) throw IntOps.overflow(c.span, k, "abs");
                    yield x.abs();
                }
                yield IntOps.abs(Type.kind(t), (Long) v, c.span);
            }
            case MIN, MAX, MIN_INDEX, MAX_INDEX -> {
                if (args.size() == 2) {
                    Object a = interp.eval(args.get(0).expr(), slots);
                    Object b = interp.eval(args.get(1).expr(), slots);
                    yield takesSecond(c.builtin, c.type, a, b) ? b : a;
                }
                Object xs = interp.eval(args.get(0).expr(), slots);
                Object[] items = items(xs);
                int n = nonEmpty(c, xs);
                boolean index = c.builtin == Builtin.MIN_INDEX || c.builtin == Builtin.MAX_INDEX;
                Builtin which = c.builtin == Builtin.MIN || c.builtin == Builtin.MIN_INDEX ? Builtin.MIN : Builtin.MAX;
                Type elem = Type.elementOf(args.get(0).expr().type);
                int best = 0;
                for (int i = 1; i < n; i++) {
                    interp.meter.elements(1);
                    if (takesSecond(which, elem, items[best], items[i])) best = i;
                }
                yield index ? (Object) (long) best : items[best];
            }
            case SUM, PRODUCT, PREFIX_SUMS -> {
                Object xs = interp.eval(args.get(0).expr(), slots);
                Object[] items = items(xs);
                int n = length(xs);
                PrimKind k = Type.kind(Type.elementOf(args.get(0).expr().type));
                boolean sum = c.builtin != Builtin.PRODUCT;
                Object total = k.isFloat ? (Object) (sum ? 0.0 : 1.0) : (Object) (sum ? 0L : 1L);
                Object[] out = c.builtin == Builtin.PREFIX_SUMS ? new Object[items.length] : null;
                if (out != null) interp.meter.slots(items.length);
                for (int i = 0; i < n; i++) {
                    interp.meter.elements(1);
                    total = interp.arith(sum ? BinOp.ADD : BinOp.MUL, k, k, total, items[i], c.span, null);
                    if (out != null) out[i] = total;
                }
                if (out == null) yield total;
                yield xs instanceof ListV ? new ListV(out, n) : new ArrV(out);
            }
            case SQRT, FLOOR, CEIL, ROUND, TRUNC, EXP, LOG, LOG2, LOG10, SIN, COS, TAN, ASIN, ACOS, ATAN -> {
                double d = (Double) interp.eval(args.get(0).expr(), slots);
                interp.meter.units(Meter.FLOAT_MATH);
                double r = switch (c.builtin) {
                    case SQRT -> Math.sqrt(d);
                    case FLOOR -> Math.floor(d);
                    case CEIL -> Math.ceil(d);
                    case ROUND -> Stdlib.round(d);
                    case EXP -> FloatMath.exp(d);
                    case LOG -> FloatMath.log(d);
                    case LOG2 -> FloatMath.log2(d);
                    case LOG10 -> FloatMath.log10(d);
                    case SIN -> FloatMath.sin(d);
                    case COS -> FloatMath.cos(d);
                    case TAN -> FloatMath.tan(d);
                    case ASIN -> FloatMath.asin(d);
                    case ACOS -> FloatMath.acos(d);
                    case ATAN -> FloatMath.atan(d);
                    default -> Stdlib.trunc(d);
                };
                yield Interpreter.round(r, c.type);
            }
            case ATAN2 -> {
                double y = (Double) interp.eval(args.get(0).expr(), slots);
                double x = (Double) interp.eval(args.get(1).expr(), slots);
                interp.meter.units(Meter.FLOAT_MATH);
                yield Interpreter.round(FloatMath.atan2(y, x), c.type);
            }
            case IS_NAN, IS_FINITE -> {
                double d = (Double) interp.eval(args.get(0).expr(), slots);
                yield c.builtin == Builtin.IS_NAN ? Double.isNaN(d) : Double.isFinite(d);
            }
            case CLAMP -> Stdlib.clamp(c.type, arg(c, 0, slots), arg(c, 1, slots), arg(c, 2, slots), c.span);
            case POW -> {
                if (Type.isFloat(c.type)) {
                    double x = (Double) interp.eval(args.get(0).expr(), slots);
                    double n = (Double) interp.eval(args.get(1).expr(), slots);
                    interp.meter.units(Meter.FLOAT_MATH);
                    yield Interpreter.round(FloatMath.pow(x, n), c.type);
                }
                yield Stdlib.pow(Type.kind(c.type), num(c, 0, slots), Type.kind(args.get(1).expr().type), num(c, 1, slots), c.span);
            }
            case GCD, LCM -> {
                long a = (Long) interp.eval(args.get(0).expr(), slots);
                long b = (Long) interp.eval(args.get(1).expr(), slots);
                PrimKind k = Type.kind(c.type);
                yield c.builtin == Builtin.GCD ? Stdlib.gcd(k, a, b, c.span) : Stdlib.lcm(k, a, b, c.span);
            }
            case WRAPPING_ADD, WRAPPING_SUB, WRAPPING_MUL, SATURATING_ADD, SATURATING_SUB, SATURATING_MUL ->
                Stdlib.wrapOrSaturate(c.builtin, Type.kind(c.type), num(c, 0, slots), num(c, 1, slots));
            case ISQRT -> {
                long a = (Long) interp.eval(args.get(0).expr(), slots);
                PrimKind k = Type.kind(c.type);
                if (k.signed && a < 0) throw new Trap(Code.R0013, c.span, "isqrt() needs a number >= 0, found " + IntOps.toString(k, a));
                yield Stdlib.isqrt(a);
            }
            case COUNT_ONES, LEADING_ZEROS, TRAILING_ZEROS -> Stdlib.bits(c.builtin, Type.kind(args.get(0).expr().type), num(c, 0, slots));
            case ROTL, ROTR -> {
                yield Stdlib.rotate(c.builtin == Builtin.ROTL, Type.kind(c.type), num(c, 0, slots), Type.kind(args.get(1).expr().type),
                    num(c, 1, slots));
            }
            case CHECKED_ADD, CHECKED_SUB, CHECKED_MUL -> {
                long a = (Long) interp.eval(args.get(0).expr(), slots);
                long b = (Long) interp.eval(args.get(1).expr(), slots);
                Long r = Stdlib.checked(c.builtin, Type.kind(args.get(0).expr().type), a, b);
                yield option(r);
            }
            case REM_EUCLID, DIV_EUCLID -> {
                long a = (Long) interp.eval(args.get(0).expr(), slots);
                long m = (Long) interp.eval(args.get(1).expr(), slots);
                PrimKind k = Type.kind(c.type);
                yield c.builtin == Builtin.REM_EUCLID ? Stdlib.remEuclid(k, a, m, c.span) : Stdlib.divEuclid(k, a, m, c.span);
            }
            case MUL_MOD -> Stdlib.mulMod(Type.kind(c.type), num(c, 0, slots), num(c, 1, slots), num(c, 2, slots), c.span);
            case PARSE_I64 -> {
                StrV s = (StrV) interp.evalRead(args.get(0).expr(), slots);
                if (args.size() == 1) yield option(Stdlib.parseIntOrNull(s, interp.meter));
                long base = (Long) interp.eval(args.get(1).expr(), slots);
                int radix = radix(c, args.get(1).expr().type, base);
                yield option(Stdlib.parseIntOrNull(s, radix, interp.meter));
            }
            case PARSE_F64 -> option(Stdlib.parseFloatOrNull((StrV) interp.evalRead(args.get(0).expr(), slots), interp.meter));
            case ANY, ALL, COUNT_IF, FIND_INDEX -> {
                Object xs = interp.eval(args.get(0).expr(), slots);
                Object[] items = items(xs);
                int n = length(xs);
                long count = 0;
                for (int i = 0; i < n; i++) {
                    interp.meter.elements(1);
                    boolean yes = test(c, items[i]);
                    switch (c.builtin) {
                        case ANY -> {
                            if (yes) yield true;
                        }
                        case ALL -> {
                            if (!yes) yield false;
                        }
                        case FIND_INDEX -> {
                            if (yes) yield (long) i;
                        }
                        default -> {
                            if (yes) count++;
                        }
                    }
                }
                yield switch (c.builtin) {
                    case ANY -> false;
                    case ALL -> true;
                    case FIND_INDEX -> -1L;
                    default -> count;
                };
            }
            case RETAIN -> {
                ListV l = (ListV) interp.ref(args.get(0).expr(), slots).get();
                int w = 0;
                for (int i = 0; i < l.len; i++) {
                    interp.meter.elements(1);
                    if (test(c, l.items[i])) l.items[w++] = l.items[i];
                }
                Arrays.fill(l.items, w, l.len, null);
                l.len = w;
                yield null;
            }
            case SORT_BY, SORT_BY_KEY -> {
                Object xs = interp.ref(args.get(0).expr(), slots).get();
                Object[] items = items(xs);
                int n = length(xs);
                Type key = c.builtin == Builtin.SORT_BY_KEY ? c.fnArgResult() : null;
                // A binary insertion sort, as the C backend's: each element goes after every one it does not come
                // before, so equal ones keep their order; before is called in the same order in both. sort_by_key puts x
                // before y when key(x) comes before key(y): key(x) once per element, and key(items[mid]) at each probe.
                for (int i = 1; i < n; i++) {
                    Object x = items[i];
                    Object kx = key != null ? apply(c, x) : null;
                    int lo = 0;
                    int hi = i;
                    while (lo < hi) {
                        int mid = lo + (hi - lo) / 2;
                        interp.meter.elements(1);
                        if (key != null ? Stdlib.compare(kx, apply(c, items[mid]), key, interp.meter) < 0 : test(c, x, items[mid])) hi = mid;
                        else lo = mid + 1;
                    }
                    if (lo < i) {
                        interp.meter.elements(i - lo);
                        System.arraycopy(items, lo, items, lo + 1, i - lo);
                        items[lo] = x;
                    }
                }
                yield null;
            }
            case HEAP_PUSH -> {
                ListV l = (ListV) interp.ref(args.get(0).expr(), slots).get();
                Type elem = ((Type.ListT) args.get(0).expr().type).elem();
                Object v = Values.coerce(interp.owned(args.get(1).expr(), slots), elem, interp.meter);
                if (l.len == l.items.length) {
                    throw new Trap(Code.R0004, c.span, "push to a full list (capacity " + l.items.length + ")",
                        TrapHints.pushFull(interp.text(args.get(0).expr().span)));
                }
                int i = l.len++;
                l.items[i] = v;
                while (i > 0) {
                    int parent = (i - 1) / 2;
                    if (!heapBefore(c, l.items[i], l.items[parent], elem)) break;
                    Stdlib.exchange(l, i, parent);
                    i = parent;
                }
                yield null;
            }
            case HEAP_POP -> {
                ListV l = (ListV) interp.ref(args.get(0).expr(), slots).get();
                Type elem = ((Type.ListT) args.get(0).expr().type).elem();
                if (l.len == 0) {
                    throw new Trap(Code.R0012, c.span, "pop from an empty list",
                        TrapHints.emptyPop("heap_pop", interp.text(args.get(0).expr().span)));
                }
                Object top = l.items[0];
                l.len--;
                l.items[0] = l.items[l.len];
                l.items[l.len] = null;
                int i = 0;
                while (true) {
                    int child = 2 * i + 1;
                    if (child >= l.len) break;
                    if (child + 1 < l.len && heapBefore(c, l.items[child + 1], l.items[child], elem)) child++;
                    if (!heapBefore(c, l.items[child], l.items[i], elem)) break;
                    Stdlib.exchange(l, i, child);
                    i = child;
                }
                yield top;
            }
            default -> runBuiltin2(c, slots);
        };
    }

    Object runBuiltin2(Call c, Object[] slots) {
        List<Arg> args = c.args;
        return switch (c.builtin) {
            case IS_DIGIT, IS_ALPHA, IS_ALNUM, IS_SPACE, IS_UPPER, IS_LOWER, IS_HEX_DIGIT, IS_PUNCT -> {
                long ch = (Long) interp.eval(args.get(0).expr(), slots);
                if (args.get(0).expr().type.equals(Type.U32)) {
                    yield switch (c.builtin) {
                        case IS_DIGIT -> Unicode.isDigit(ch);
                        case IS_ALPHA -> Unicode.isAlpha(ch);
                        case IS_ALNUM -> Unicode.isAlnum(ch);
                        case IS_SPACE -> Unicode.isSpace(ch);
                        case IS_UPPER -> Unicode.isUpper(ch);
                        case IS_HEX_DIGIT -> ch < 128 && Stdlib.isHexDigit(ch);
                        case IS_PUNCT -> Unicode.isPunct(ch);
                        default -> Unicode.isLower(ch);
                    };
                }
                yield switch (c.builtin) {
                    case IS_DIGIT -> Stdlib.isDigit(ch);
                    case IS_ALPHA -> Stdlib.isAlpha(ch);
                    case IS_ALNUM -> Stdlib.isAlpha(ch) || Stdlib.isDigit(ch);
                    case IS_SPACE -> Stdlib.isSpace(ch);
                    case IS_UPPER -> Stdlib.isUpper(ch);
                    case IS_HEX_DIGIT -> Stdlib.isHexDigit(ch);
                    case IS_PUNCT -> ch > ' ' && ch < 127 && !Stdlib.isAlpha(ch) && !Stdlib.isDigit(ch);
                    default -> Stdlib.isLower(ch);
                };
            }
            case TO_UPPER, TO_LOWER -> {
                Object v = interp.eval(args.get(0).expr(), slots);
                boolean upper = c.builtin == Builtin.TO_UPPER;
                if (v instanceof StrV s) yield Stdlib.mapCase(s, upper ? 1 : 0, interp.meter);
                if (args.get(0).expr().type.equals(Type.U32)) yield upper ? Unicode.toUpper((Long) v) : Unicode.toLower((Long) v);
                yield upper ? Stdlib.toUpper((Long) v) : Stdlib.toLower((Long) v);
            }
            case LAST_INDEX_OF -> {
                Object xs = interp.eval(args.get(0).expr(), slots);
                Object x = interp.eval(args.get(1).expr(), slots);
                yield xs instanceof StrV s ? (long) Stdlib.findLast(s.b, s.len, Stdlib.pattern(x, interp.meter), interp.meter)
                    : Stdlib.lastIndexOf(xs, x, Type.elementOf(args.get(0).expr().type), interp.meter);
            }
            case CONTAINS, INDEX_OF -> {
                Object xs = interp.eval(args.get(0).expr(), slots);
                Object x = interp.eval(args.get(1).expr(), slots);
                Type ct = args.get(0).expr().type;
                if (ct instanceof Type.MapT mt) yield Stdlib.find(((MapV) xs).keys, ((MapV) xs).len, x, mt.key(), interp.meter) >= 0;
                if (ct instanceof Type.SetT st) yield Stdlib.find(((ListV) xs).items, ((ListV) xs).len, x, st.elem(), interp.meter) >= 0;
                if (xs instanceof DequeV d) {
                    for (int i = 0; i < d.len; i++) {
                        interp.meter.elements(1);
                        if (Values.equal(d.get(i), x, ((Type.DequeT) ct).elem(), interp.meter)) yield true;
                    }
                    yield false;
                }
                int from = 0;
                if (args.size() == 3) {
                    long f = (Long) interp.eval(args.get(2).expr(), slots);
                    PrimKind fk = Type.kind(args.get(2).expr().type);
                    int n = length(xs);
                    if (!Stdlib.within(f, n) || fk == PrimKind.U64 && f < 0) {
                        throw new Trap(Code.R0003, c.span, "index_of start " + IntOps.toString(fk, f) + " is out of range for length " + n);
                    }
                    from = (int) f;
                }
                long at = xs instanceof StrV s ? Stdlib.find(s.b, s.len, Stdlib.pattern(x, interp.meter), from, interp.meter)
                    : Stdlib.indexOf(xs, x, Type.elementOf(args.get(0).expr().type), from, interp.meter);
                yield c.builtin == Builtin.CONTAINS ? (Object) (at >= 0) : (Object) at;
            }
            case COUNT -> {
                Object xs = interp.eval(args.get(0).expr(), slots);
                Object x = interp.eval(args.get(1).expr(), slots);
                yield xs instanceof StrV s ? Stdlib.count(s, Stdlib.pattern(x, interp.meter), c.span, interp.meter)
                    : Stdlib.count(xs, x, Type.elementOf(args.get(0).expr().type), interp.meter);
            }
            case STARTS_WITH, ENDS_WITH -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                byte[] p = Stdlib.pattern(interp.eval(args.get(1).expr(), slots), interp.meter);
                yield c.builtin == Builtin.STARTS_WITH ? Stdlib.startsWith(s, p, interp.meter) : Stdlib.endsWith(s, p, interp.meter);
            }
            case SLICE -> {
                Object xs = interp.eval(args.get(0).expr(), slots);
                long from = (Long) interp.eval(args.get(1).expr(), slots);
                long to = (Long) interp.eval(args.get(2).expr(), slots);
                yield Stdlib.slice(xs, c.type, from, Type.kind(args.get(1).expr().type), to,
                    Type.kind(args.get(2).expr().type), c.span, interp.meter);
            }
            case TRIM, TRIM_START, TRIM_END -> {
                yield Stdlib.trim((StrV) interp.eval(args.get(0).expr(), slots), c.builtin != Builtin.TRIM_END,
                    c.builtin != Builtin.TRIM_START, false, interp.meter);
            }
            case IS_UTF8 -> Stdlib.isUtf8((StrV) interp.eval(args.get(0).expr(), slots), interp.meter);
            case CHAR_COUNT -> Stdlib.charCount((StrV) interp.eval(args.get(0).expr(), slots), interp.meter);
            case CHARS -> Stdlib.chars((StrV) interp.eval(args.get(0).expr(), slots), (Type.ListT) c.type, c.span, interp.meter);
            case PUSH_CHAR -> {
                Interpreter.Ref target = interp.ref(args.get(0).expr(), slots);
                long cp = (Long) interp.eval(args.get(1).expr(), slots);
                Stdlib.pushChar((StrV) target.get(), cp, Type.kind(args.get(1).expr().type), c.span);
                yield null;
            }
            case SLICE_CHARS -> {
                StrV xs = (StrV) interp.eval(args.get(0).expr(), slots);
                long from = (Long) interp.eval(args.get(1).expr(), slots);
                long to = (Long) interp.eval(args.get(2).expr(), slots);
                yield Stdlib.sliceChars(xs, from, Type.kind(args.get(1).expr().type), to, Type.kind(args.get(2).expr().type),
                    c.span, interp.meter);
            }
            case SPLIT_CSV -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                byte sep = args.size() > 1 ? (byte) (long) (Long) interp.eval(args.get(1).expr(), slots) : (byte) ',';
                Type.ListT lt = (Type.ListT) c.type;
                interp.meter.slots(lt.cap());
                ListV r = new ListV(new Object[lt.cap()], 0);
                Stdlib.csv("split_csv", r, s, sep, lt, false, c.span, interp.meter);
                yield r;
            }
            case TRY_SPLIT_CSV -> {
                ListV parts = (ListV) interp.ref(args.get(0).expr(), slots).get();
                StrV s = (StrV) interp.eval(args.get(1).expr(), slots);
                byte sep = args.size() > 2 ? (byte) (long) (Long) interp.eval(args.get(2).expr(), slots) : (byte) ',';
                yield Stdlib.csv("split_csv", parts, s, sep, (Type.ListT) args.get(0).expr().type, true, c.span, interp.meter);
            }
            case TRY_SPLIT, TRY_WORDS -> {
                ListV parts = (ListV) interp.ref(args.get(0).expr(), slots).get();
                StrV s = (StrV) interp.eval(args.get(1).expr(), slots);
                byte[] sep = c.builtin == Builtin.TRY_SPLIT ? Stdlib.pattern(interp.eval(args.get(2).expr(), slots), interp.meter) : null;
                yield Stdlib.trySplit(parts, s, sep, (Type.ListT) args.get(0).expr().type, c.span, interp.meter);
            }
            case CONCAT -> {
                // Every part is evaluated before any is written, as print does, so a trap in one writes none of them.
                Object[] values = new Object[args.size()];
                for (int i = 0; i < values.length; i++) values[i] = interp.eval(args.get(i).expr(), slots);
                ByteArrayOutputStream text = new ByteArrayOutputStream();
                for (int i = 0; i < values.length; i++) Format.format(ByteSink.of(text), values[i], args.get(i).expr().type, false, interp.meter);
                yield interp.text(c, text.toByteArray());
            }
            case FIXED -> {
                double x = (Double) interp.eval(args.get(0).expr(), slots);
                long d = (Long) interp.eval(args.get(1).expr(), slots);
                PrimKind k = Type.kind(args.get(1).expr().type);
                if (!inRange(k, d, Format.MAX_DECIMALS)) {
                    throw new Trap(Code.R0013, c.span, "fixed() needs 0 to " + Format.MAX_DECIMALS + " decimals, found "
                        + IntOps.toString(k, d));
                }
                interp.meter.units(Meter.floatText(x));
                yield interp.text(c, Format.formatFixed(x, (int) d).getBytes(StandardCharsets.US_ASCII));
            }
            case TO_BASE -> {
                long n = (Long) interp.eval(args.get(0).expr(), slots);
                long base = (Long) interp.eval(args.get(1).expr(), slots);
                int radix = radix(c, args.get(1).expr().type, base);
                String t = IntOps.toBig(Type.kind(args.get(0).expr().type), n).toString(radix);
                yield interp.text(c, t.getBytes(StandardCharsets.US_ASCII));
            }
            case PAD_LEFT, PAD_RIGHT, PAD_CENTER -> {
                Expr value = args.get(0).expr();
                ByteArrayOutputStream text = new ByteArrayOutputStream();
                Format.format(ByteSink.of(text), interp.eval(value, slots), value.type, false, interp.meter);
                long width = (Long) interp.eval(args.get(1).expr(), slots);
                byte fill = (byte) (long) (Long) interp.eval(args.get(2).expr(), slots);
                PrimKind k = Type.kind(args.get(1).expr().type);
                if (!(k.signed && width < 0) && !inRange(k, width, Format.MAX_PAD)) {
                    throw new Trap(Code.R0013, c.span, c.name + "() width must be at most " + Format.MAX_PAD + ", found "
                        + IntOps.toString(k, width));
                }
                byte[] t = text.toByteArray();
                int pad = (int) Math.max(0, width - t.length);
                byte[] out = new byte[t.length + pad];
                int at = c.builtin == Builtin.PAD_LEFT ? pad : c.builtin == Builtin.PAD_CENTER ? pad / 2 : 0;
                System.arraycopy(t, 0, out, at, t.length);
                Arrays.fill(out, 0, at, fill);
                Arrays.fill(out, at + t.length, out.length, fill);
                if (pad > 0 && at > 0 && c.builtin == Builtin.PAD_LEFT && fill == '0' && t[0] == '-' && Builtin.zeroPadsAfterSign(value)) {
                    out[0] = '-';
                    out[pad] = '0';
                }
                yield interp.text(c, out);
            }
            case IS_FLOAT -> Stdlib.isFloat((StrV) interp.evalRead(args.get(0).expr(), slots), interp.meter);
            case IS_INT -> Stdlib.isInt((StrV) interp.evalRead(args.get(0).expr(), slots), interp.meter);
            case SPLIT, WORDS -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                byte[] sep = c.builtin == Builtin.SPLIT ? Stdlib.pattern(interp.eval(args.get(1).expr(), slots), interp.meter) : null;
                yield Stdlib.split(c.name, s, sep, (Type.ListT) c.type, c.span, interp.meter);
            }
            case JOIN -> {
                Object parts = interp.eval(args.get(0).expr(), slots);
                byte[] sep = Stdlib.pattern(interp.eval(args.get(1).expr(), slots), interp.meter);
                yield Stdlib.join(parts, sep, (Type.Str) c.type, c.span, interp.meter);
            }
            case REPLACE -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                byte[] from = Stdlib.pattern(interp.eval(args.get(1).expr(), slots), interp.meter);
                byte[] to = Stdlib.pattern(interp.eval(args.get(2).expr(), slots), interp.meter);
                yield Stdlib.replace(s, from, to, (Type.Str) c.type, c.span, interp.meter);
            }
            case SORT, REVERSE -> {
                Object xs = interp.ref(args.get(0).expr(), slots).get();
                if (c.builtin == Builtin.SORT) Stdlib.sort(xs, args.get(0).expr().type, interp.meter);
                else Stdlib.reverse(xs, interp.meter);
                yield null;
            }
            case DEDUP -> {
                Stdlib.dedup(interp.ref(args.get(0).expr(), slots).get(), args.get(0).expr().type, interp.meter);
                yield null;
            }
            case BINARY_SEARCH, LOWER_BOUND, UPPER_BOUND -> {
                Object xs = interp.eval(args.get(0).expr(), slots);
                Type elem = Type.elementOf(args.get(0).expr().type);
                Object x = interp.eval(args.get(1).expr(), slots);
                // A str is compared as it is, whatever its capacity: copying it to the element's could cut it short.
                if (!(elem instanceof Type.Str)) x = Values.coerce(x, elem, interp.meter);
                if (c.builtin == Builtin.BINARY_SEARCH) yield Stdlib.binarySearch(items(xs), length(xs), x, elem, interp.meter);
                yield (long) Stdlib.bound(items(xs), length(xs), x, elem, c.builtin == Builtin.UPPER_BOUND, interp.meter);
            }
            case INSERT -> {
                if (args.get(0).expr().type instanceof Type.MapT mt) {
                    MapV m = (MapV) interp.ref(args.get(0).expr(), slots).get();
                    Object k = Values.coerce(interp.owned(args.get(1).expr(), slots), mt.key(), interp.meter);
                    Object v = Values.coerce(interp.owned(args.get(2).expr(), slots), mt.value(), interp.meter);
                    Stdlib.mapPut(m, k, v, mt.key(), c.span, interp.meter);
                    yield null;
                }
                if (args.get(0).expr().type instanceof Type.SetT st) {
                    ListV s = (ListV) interp.ref(args.get(0).expr(), slots).get();
                    Stdlib.setInsert(s, Values.coerce(interp.owned(args.get(1).expr(), slots), st.elem(), interp.meter), st.elem(), c.span, interp.meter);
                    yield null;
                }
                Object xs = interp.ref(args.get(0).expr(), slots).get();
                long i = (Long) interp.eval(args.get(1).expr(), slots);
                Type elem = Type.elementOf(args.get(0).expr().type);
                Object v = Values.coerce(interp.owned(args.get(2).expr(), slots), elem, interp.meter);
                Stdlib.insert(xs, i, Type.kind(args.get(1).expr().type), v, c.span, interp.meter);
                yield null;
            }
            case REMOVE -> {
                if (args.get(0).expr().type instanceof Type.MapT mt) {
                    MapV m = (MapV) interp.ref(args.get(0).expr(), slots).get();
                    yield Stdlib.mapRemove(m, interp.eval(args.get(1).expr(), slots), mt.key(), interp.meter);
                }
                if (args.get(0).expr().type instanceof Type.SetT st) {
                    ListV s = (ListV) interp.ref(args.get(0).expr(), slots).get();
                    yield Stdlib.setRemove(s, interp.eval(args.get(1).expr(), slots), st.elem(), interp.meter);
                }
                Object xs = interp.ref(args.get(0).expr(), slots).get();
                yield Stdlib.remove(xs, num(c, 1, slots), Type.kind(args.get(1).expr().type), c.span, interp.meter);
            }
            case COMPARE -> (long) Integer.signum(Stdlib.compare(arg(c, 0, slots), arg(c, 1, slots), args.get(0).expr().type, interp.meter));
            case KEYS, VALUES -> {
                Type.MapT mt = (Type.MapT) args.get(0).expr().type;
                MapV m = (MapV) interp.eval(args.get(0).expr(), slots);
                Object[] from = c.builtin == Builtin.KEYS ? m.keys : m.vals;
                interp.meter.slots(mt.cap());
                interp.meter.elements(m.len);
                Object[] out = new Object[mt.cap()];
                for (int i = 0; i < m.len; i++) out[i] = Values.copy(from[i], interp.meter);
                yield new ListV(out, m.len);
            }
            case DAYS_FROM_DATE -> {
                long y = (Long) interp.eval(args.get(0).expr(), slots);
                long m = (Long) interp.eval(args.get(1).expr(), slots);
                long d = (Long) interp.eval(args.get(2).expr(), slots);
                if (!Stdlib.dateExists(y, m, d)) {
                    throw new Trap(Code.R0013, c.span, "days_from_date() needs a date that exists, in the years 1 to 9999, "
                        + "found year " + y + ", month " + m + ", day " + d);
                }
                yield Stdlib.daysFromDate(y, m, d);
            }
            case DATE_FROM_DAYS -> {
                long z = days(c, (Long) interp.eval(args.get(0).expr(), slots));
                interp.meter.elements(1);
                long[] ymd = Stdlib.dateFromDays(z);
                yield new StructV(new Object[] {ymd[0], ymd[1], ymd[2]});
            }
            case WEEKDAY -> (Math.floorMod(num(c, 0, slots), 7L) + 3) % 7 + 1;
            case PARSE_DATE -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                interp.meter.bytes(Math.min(s.len, 10));
                long d = Stdlib.parseDate(s);
                yield option(d == Long.MIN_VALUE ? null : d);
            }
            case HASH -> {
                Object v = interp.eval(args.get(0).expr(), slots);
                long h = 0xcbf29ce484222325L;
                if (v instanceof StrV s) {
                    interp.meter.bytesOneByOne(s.len);
                    for (int i = 0; i < s.len; i++) h = (h ^ (s.b[i] & 0xff)) * 0x100000001b3L;
                } else {
                    Object[] items = items(v);
                    int n = length(v);
                    interp.meter.bytesOneByOne(n);
                    for (int i = 0; i < n; i++) h = (h ^ ((Long) items[i] & 0xff)) * 0x100000001b3L;
                }
                yield h;
            }
            case VARIANTS -> {
                Object[] vals = new Object[args.size()];
                for (int i = 0; i < vals.length; i++) vals[i] = interp.eval(args.get(i).expr(), slots);
                interp.meter.slots(vals.length);
                yield new ArrV(vals);
            }
            default -> runBuiltin3(c, slots);
        };
    }

    Object runBuiltin3(Call c, Object[] slots) {
        List<Arg> args = c.args;
        return switch (c.builtin) {
            case GET_OR -> {
                Type.MapT mt = (Type.MapT) args.get(0).expr().type;
                MapV m = (MapV) interp.eval(args.get(0).expr(), slots);
                Object k = interp.eval(args.get(1).expr(), slots);
                Object d = interp.eval(args.get(2).expr(), slots);
                int i = Stdlib.find(m.keys, m.len, k, mt.key(), interp.meter);
                // The value found is the map's own, and a default in a variable or constant is that one's: the result is
                // a copy of either, as the C backend makes, so that storing it and changing it changes neither.
                Object v = i >= 0 ? m.vals[i] : d;
                if (i >= 0 || Interpreter.stored(args.get(2).expr())) v = Values.copy(v, interp.meter);
                yield Values.coerce(v, mt.value(), interp.meter);
            }
            case UNWRAP_OR -> {
                Expr o = args.get(0).expr();
                EnumV e = (EnumV) interp.eval(o, slots);
                Expr d = args.get(1).expr();
                Object dv = interp.eval(d, slots);
                boolean ok = Interpreter.succeeded(o.type, e);
                // As get_or: the value is the variable's or the default's own, so the result is a copy of either.
                Object v = ok ? e.payload[0] : dv;
                if (Interpreter.stored(ok ? o : d)) v = Values.copy(v, interp.meter);
                yield Values.coerce(v, c.type, interp.meter);
            }
            case IS_SOME, IS_NONE, IS_OK, IS_ERR -> {
                Expr o = args.get(0).expr();
                boolean ok = Interpreter.succeeded(o.type, (EnumV) interp.eval(o, slots));
                yield c.builtin == Builtin.IS_SOME || c.builtin == Builtin.IS_OK ? ok : !ok;
            }
            case STRIP_PREFIX, STRIP_SUFFIX -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                byte[] p = Stdlib.pattern(interp.eval(args.get(1).expr(), slots), interp.meter);
                boolean prefix = c.builtin == Builtin.STRIP_PREFIX;
                boolean has = prefix ? Stdlib.startsWith(s, p, interp.meter) : Stdlib.endsWith(s, p, interp.meter);
                int from = has && prefix ? p.length : 0;
                int to = has && !prefix ? s.len - p.length : s.len;
                interp.meter.bytes(s.b.length);
                byte[] b = new byte[s.b.length];
                System.arraycopy(s.b, from, b, 0, to - from);
                yield new StrV(b, to - from);
            }
            case TO_JSON -> {
                Expr e = args.get(0).expr();
                ByteArrayOutputStream out = new Bytes();
                JsonText.write(out, interp.eval(e, slots), e.type, c.span, interp.meter);
                yield interp.text(c, out.toByteArray());
            }
            case VARIANT_NAME -> {
                Expr e = args.get(0).expr();
                EnumV ev = (EnumV) interp.eval(e, slots);
                yield interp.text(c, ((Type.EnumT) e.type).decl().variants.get(ev.tag).name.getBytes(StandardCharsets.UTF_8));
            }
            case PARSE_VARIANT -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                interp.meter.bytes(s.len);
                List<Variant> vs = ((Type.EnumT) ((Type.EnumT) c.type).decl().variants.get(1).payload.get(0)).decl().variants;
                for (Variant v : vs) {
                    byte[] name = v.name.getBytes(StandardCharsets.UTF_8);
                    if (Arrays.equals(s.b, 0, s.len, name, 0, name.length)) yield option(new EnumV(v.index, new Object[0]));
                }
                yield option(null);
            }
            case FROM_JSON -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                interp.meter.bytes(s.len);
                Object v = JsonValues.decodeText(s.b, s.len, ((Type.EnumT) c.type).decl().variants.get(1).payload.get(0), interp.meter);
                if (v == null) yield option(null);
                interp.meter.elements(1);
                yield option(v);
            }
            case RE_REPLACE, RE_SPLIT -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                Regex.Program prog = regex(c, (StrV) interp.eval(args.get(1).expr(), slots));
                byte[] to = c.builtin == Builtin.RE_REPLACE ? Stdlib.pattern(interp.eval(args.get(2).expr(), slots), interp.meter) : null;
                int cap = c.type instanceof Type.Str st ? st.cap() : 0;
                byte[] out = to != null ? new byte[cap] : null;
                long need = 0;
                Type.ListT lt = c.type instanceof Type.ListT l ? l : null;
                ListV parts = null;
                if (lt != null) {
                    interp.meter.slots(lt.cap());
                    parts = new ListV(new Object[lt.cap()], 0);
                }
                int pos = 0;
                int noEmpty = -1;
                while (true) {
                    long m = regexRun(c, prog, s, false, pos, noEmpty, interp.meter);
                    int from = m < 0 ? s.len : (int) (m >>> 32);
                    int end = m < 0 ? s.len : (int) (m & 0xFFFFFFFFL);
                    if (parts != null) {
                        Stdlib.piece("re_split", parts, s, pos, from, ((Type.Str) lt.elem()).cap(), lt, false, c.span, interp.meter);
                    } else {
                        need = put(out, need, s.b, pos, from - pos);
                        if (m >= 0) need = put(out, need, to, 0, to.length);
                    }
                    if (m < 0) break;
                    noEmpty = from == end ? end : -1;
                    pos = end;
                }
                if (parts != null) yield parts;
                if (need > cap) {
                    throw new Trap(Code.R0004, c.span, "re_replace needs " + need + " bytes, more than str capacity " + cap,
                        TrapHints.resultText("re_replace"));
                }
                interp.meter.bytes(cap + need);
                yield new StrV(out, (int) need);
            }
            case RE_MATCH, RE_FIND -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                StrV p = (StrV) interp.eval(args.get(1).expr(), slots);
                Object f = args.size() == 3 ? interp.eval(args.get(2).expr(), slots) : null;
                Regex.Program prog = regex(c, p);
                int from = f == null ? 0 : regexFrom(c, f, s);
                long r = regexRun(c, prog, s, c.builtin == Builtin.RE_MATCH, from, -1, interp.meter);
                if (c.builtin == Builtin.RE_MATCH) yield r >= 0;
                if (r < 0) yield option(null);
                interp.meter.elements(1);
                yield option(new StructV(new Object[] {r >>> 32, r & 0xFFFFFFFFL}));
            }
            case RE_GROUP -> {
                Regex.Program prog = regex(c, (StrV) interp.eval(args.get(0).expr(), slots));
                StrV name = (StrV) interp.eval(args.get(1).expr(), slots);
                interp.meter.bytes(name.len);
                int g = prog.group(name.b, name.len);
                if (g < 0) {
                    throw new Trap(Code.R0013, c.span, "re_group() pattern has no group named \"" + new String(name.b, 0, name.len,
                        java.nio.charset.StandardCharsets.UTF_8) + "\"");
                }
                yield (long) g;
            }
            case RE_CAPTURES -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                StrV p = (StrV) interp.eval(args.get(1).expr(), slots);
                Object f = args.size() == 3 ? interp.eval(args.get(2).expr(), slots) : null;
                Regex.Program prog = regex(c, p);
                int from = f == null ? 0 : regexFrom(c, f, s);
                Type.ListT lt = (Type.ListT) optionPayload(c);
                if (prog.groups + 1 > lt.cap()) {
                    throw new Trap(Code.R0004, c.span, "re_captures makes " + (prog.groups + 1) + " pieces, the match and its "
                        + prog.groups + " group(s), more than the capacity of " + lt, TrapHints.pieces("re_captures"));
                }
                int[] m;
                try {
                    m = Regex.captures(prog, s.b, s.len, from, interp.meter);
                } catch (Regex.Backtracking e) {
                    throw new Trap(Code.R0013, c.span, c.name + "() pattern " + e.getMessage());
                }
                if (m == null) yield option(null);
                interp.meter.slots(lt.cap());
                ListV parts = new ListV(new Object[lt.cap()], 0);
                int k = ((Type.Str) lt.elem()).cap();
                for (int g = 0; g <= prog.groups; g++) {
                    int a = g == 0 ? m[0] : m[2 * g];
                    int b = g == 0 ? m[1] : m[2 * g + 1];
                    if (a < 0 || b < a) {
                        a = 0;
                        b = 0;
                    }
                    Stdlib.piece("re_captures", parts, s, a, b, k, lt, false, c.span, interp.meter);
                }
                yield option(parts);
            }
            case OK_OR -> {
                Expr o = args.get(0).expr();
                EnumV e = (EnumV) interp.eval(o, slots);
                Expr d = args.get(1).expr();
                Object err = interp.eval(d, slots);
                Type.EnumT rt = (Type.EnumT) c.type;
                if (Interpreter.succeeded(o.type, e)) {
                    Object v = e.payload[0];
                    if (Interpreter.stored(o)) v = Values.copy(v, interp.meter);
                    yield new EnumV(0, new Object[] {Values.coerce(v, rt.decl().variants.get(0).payload.get(0), interp.meter)});
                }
                if (Interpreter.stored(d)) err = Values.copy(err, interp.meter);
                yield new EnumV(1, new Object[] {Values.coerce(err, rt.decl().variants.get(1).payload.get(0), interp.meter)});
            }
            case OK -> {
                Expr o = args.get(0).expr();
                EnumV e = (EnumV) interp.eval(o, slots);
                if (!Interpreter.succeeded(o.type, e)) yield option(null);
                Object v = e.payload[0];
                if (Interpreter.stored(o)) v = Values.copy(v, interp.meter);
                yield option(Values.coerce(v, optionPayload(c), interp.meter));
            }
            case SPLIT_ONCE -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                byte[] sep = Stdlib.pattern(interp.eval(args.get(1).expr(), slots), interp.meter);
                if (sep.length == 0) throw new Trap(Code.R0013, c.span, "split_once separator is empty");
                int at = Stdlib.find(s.b, s.len, sep, 0, interp.meter);
                if (at < 0) yield option(null);
                // Each piece has the capacity of its element of the result, at least that of s.
                List<Type> caps = ((Type.TupleT) ((Type.EnumT) c.type).decl().variants.get(1).payload.get(0)).elems();
                int cap0 = ((Type.Str) caps.get(0)).cap();
                int cap1 = ((Type.Str) caps.get(1)).cap();
                interp.meter.bytes((long) cap0 + cap1);
                byte[] before = new byte[cap0];
                System.arraycopy(s.b, 0, before, 0, at);
                byte[] after = new byte[cap1];
                int rest = s.len - at - sep.length;
                System.arraycopy(s.b, at + sep.length, after, 0, rest);
                interp.meter.elements(1);
                yield option(new StructV(new Object[] {new StrV(before, at), new StrV(after, rest)}));
            }
            case REPEAT -> {
                byte[] p = Stdlib.pattern(interp.eval(args.get(0).expr(), slots), interp.meter);
                long n = (Long) interp.eval(args.get(1).expr(), slots);
                PrimKind k = Type.kind(args.get(1).expr().type);
                if (!inRange(k, n, Format.MAX_PAD)) {
                    throw new Trap(Code.R0013, c.span, "repeat() needs a count of 0 to " + Format.MAX_PAD + ", found "
                        + IntOps.toString(k, n));
                }
                long total = p.length * n;
                if (total > Format.MAX_PAD) {
                    throw new Trap(Code.R0013, c.span, "repeat() would make " + total + " bytes, more than " + Format.MAX_PAD);
                }
                byte[] out = new byte[(int) total];
                // Doubling what is written so far: a few bulk copies, however many short pieces there are.
                if (total > 0) {
                    System.arraycopy(p, 0, out, 0, p.length);
                    for (int done = p.length; done < total; done *= 2) {
                        System.arraycopy(out, 0, out, done, (int) Math.min(done, total - done));
                    }
                }
                yield interp.text(c, out);
            }
            case MIN_BY, MAX_BY -> {
                Expr xs = args.get(0).expr();
                Object v = interp.eval(xs, slots);
                Object[] items = items(v);
                int n = nonEmpty(c, v);
                boolean min = c.builtin == Builtin.MIN_BY;
                Object best = items[0];
                for (int i = 1; i < n; i++) {
                    interp.meter.elements(1);
                    // The first of the smallest: x replaces it only when x comes before it; of the largest, when it comes
                    // before x.
                    if (min ? test(c, items[i], best) : test(c, best, items[i])) best = items[i];
                }
                yield Interpreter.stored(xs) ? Values.copy(best, interp.meter) : best;
            }
            case POP_FRONT -> {
                Object xs = interp.ref(args.get(0).expr(), slots).get();
                int n = length(xs);
                if (n == 0) {
                    throw new Trap(Code.R0012, c.span, "pop_front from an empty "
                            + (xs instanceof StrV ? "str" : xs instanceof DequeV ? "deque" : "list"),
                        TrapHints.emptyPop("pop_front", interp.text(args.get(0).expr().span)));
                }
                if (xs instanceof DequeV d) {
                    Object v = d.items[d.head];
                    d.items[d.head] = null;
                    d.head = d.slot(1);
                    d.len--;
                    yield v;
                }
                yield Stdlib.remove(xs, 0, PrimKind.I64, c.span, interp.meter);
            }
            case SWAP -> {
                if (args.size() == 2) {
                    Interpreter.Ref a = interp.ref(args.get(0).expr(), slots);
                    Interpreter.Ref b = interp.ref(args.get(1).expr(), slots);
                    Object x = a.get();
                    a.set(b.get());
                    b.set(x);
                    yield null;
                }
                Object xs = interp.ref(args.get(0).expr(), slots).get();
                long i = (Long) interp.eval(args.get(1).expr(), slots);
                long j = (Long) interp.eval(args.get(2).expr(), slots);
                Stdlib.swap(xs, i, Type.kind(args.get(1).expr().type), j, Type.kind(args.get(2).expr().type), c.span, interp.meter);
                yield null;
            }
            case UNION, INTERSECTION, DIFFERENCE, SYMMETRIC_DIFFERENCE -> {
                Type.SetT st = (Type.SetT) c.type;
                ListV a = (ListV) interp.eval(args.get(0).expr(), slots);
                ListV b = (ListV) interp.eval(args.get(1).expr(), slots);
                yield Stdlib.setOp(c.builtin, a, b, st, c.span, interp.meter);
            }
            case IS_SORTED -> {
                Object xs = interp.eval(args.get(0).expr(), slots);
                if (xs instanceof StrV str) {
                    interp.meter.bytes(str.len);
                    for (int i = 1; i < str.len; i++) if ((str.b[i - 1] & 0xFF) > (str.b[i] & 0xFF)) yield false;
                    yield true;
                }
                Object[] items = items(xs);
                int n = length(xs);
                Type elem = Type.elementOf(args.get(0).expr().type);
                for (int i = 1; i < n; i++) {
                    interp.meter.elements(1);
                    if (Stdlib.compare(items[i - 1], items[i], elem, interp.meter) > 0) yield false;
                }
                yield true;
            }
            case EXTEND -> {
                ListV l = (ListV) interp.ref(args.get(0).expr(), slots).get();
                Expr ys = args.get(1).expr();
                Object v = interp.eval(ys, slots);
                Object[] items = items(v);
                int n = length(v);
                if (n > l.items.length - l.len) {
                    throw new Trap(Code.R0004, c.span, "extend exceeds list capacity " + l.items.length + " (length " + l.len
                        + ", adding " + n + ")", TrapHints.extendFull(interp.text(args.get(0).expr().span)));
                }
                Type elem = Type.elementOf(args.get(0).expr().type);
                boolean copy = Interpreter.stored(ys);
                for (int i = 0; i < n; i++) {
                    interp.meter.elements(1);
                    Object x = copy ? Values.copy(items[i], interp.meter) : items[i];
                    l.items[l.len++] = Values.coerce(x, elem, interp.meter);
                }
                yield null;
            }
            case FILL -> {
                Object xs = interp.ref(args.get(0).expr(), slots).get();
                Type elem = Type.elementOf(args.get(0).expr().type);
                Object v = Values.coerce(interp.owned(args.get(1).expr(), slots), elem, interp.meter);
                if (xs instanceof StrV str) {
                    interp.meter.bytes(str.len);
                    Arrays.fill(str.b, 0, str.len, (byte) (long) (Long) v);
                    yield null;
                }
                Object[] items = items(xs);
                int n = length(xs);
                for (int i = 0; i < n; i++) {
                    interp.meter.elements(1);
                    items[i] = i == 0 ? v : Values.copy(v, interp.meter);
                }
                yield null;
            }
            case ROTATE -> {
                Object xs = interp.ref(args.get(0).expr(), slots).get();
                long k = (Long) interp.eval(args.get(1).expr(), slots);
                PrimKind kk = Type.kind(args.get(1).expr().type);
                int n = length(xs);
                if (n == 0) yield null;
                int r = (int) (kk.signed ? Math.floorMod(k, (long) n) : Long.remainderUnsigned(k, n));
                if (r == 0) yield null;
                if (xs instanceof StrV str) {
                    interp.meter.bytes(n);
                    byte[] head = Arrays.copyOfRange(str.b, 0, r);
                    System.arraycopy(str.b, r, str.b, 0, n - r);
                    System.arraycopy(head, 0, str.b, n - r, r);
                    yield null;
                }
                Object[] items = items(xs);
                interp.meter.elements(n);
                Object[] head = Arrays.copyOfRange(items, 0, r);
                System.arraycopy(items, r, items, 0, n - r);
                System.arraycopy(head, 0, items, n - r, r);
                yield null;
            }
            case GET -> {
                Type.MapT mt = (Type.MapT) args.get(0).expr().type;
                MapV m = (MapV) interp.eval(args.get(0).expr(), slots);
                Object k = interp.eval(args.get(1).expr(), slots);
                int i = Stdlib.find(m.keys, m.len, k, mt.key(), interp.meter);
                yield option(i >= 0 ? Values.copy(m.vals[i], interp.meter) : null);
            }
            case FIRST_KEY, LAST_KEY, FLOOR_KEY, CEIL_KEY -> {
                Object v = interp.eval(args.get(0).expr(), slots);
                Object[] keys = v instanceof MapV m ? m.keys : ((ListV) v).items;
                int n = v instanceof MapV m ? m.len : ((ListV) v).len;
                Type t = args.get(0).expr().type;
                Type kt = t instanceof Type.MapT mt ? mt.key() : ((Type.SetT) t).elem();
                int at = switch (c.builtin) {
                    case FIRST_KEY -> n > 0 ? 0 : -1;
                    case LAST_KEY -> n - 1;
                    default -> {
                        Object k = interp.eval(args.get(1).expr(), slots);
                        int i = Stdlib.find(keys, n, k, kt, interp.meter);
                        if (i >= 0) yield i;
                        // Not there: -i - 1 is where it would go, after the keys before it and before those after it.
                        int pos = -i - 1;
                        yield c.builtin == Builtin.FLOOR_KEY ? pos - 1 : pos < n ? pos : -1;
                    }
                };
                yield option(at >= 0 ? Values.copy(keys[at], interp.meter) : null);
            }
            case COMPLEMENT -> {
                Type.SetT st = (Type.SetT) c.type;
                ListV a = (ListV) interp.eval(args.get(0).expr(), slots);
                int n = ((Type.EnumT) st.elem()).decl().variants.size();
                interp.meter.slots(n);
                Object[] out = new Object[st.cap()];
                int k = 0;
                int i = 0;
                for (int tag = 0; tag < n; tag++) {
                    if (i < a.len && ((EnumV) a.items[i]).tag == tag) {
                        i++;
                        continue;
                    }
                    if (k == out.length) throw new Trap(Code.R0004, c.span, "complement exceeds set capacity " + st.cap());
                    out[k++] = new EnumV(tag, new Object[0]);
                }
                yield new ListV(out, k);
            }
            case TO_BITS -> {
                ListV a = (ListV) interp.eval(args.get(0).expr(), slots);
                interp.meter.elements(a.len);
                long bits = 0;
                for (int i = 0; i < a.len; i++) bits |= 1L << ((EnumV) a.items[i]).tag;
                yield bits;
            }
            case FROM_BITS -> {
                long bits = (Long) interp.eval(args.get(0).expr(), slots);
                Type.SetT st = (Type.SetT) ((Type.EnumT) c.type).decl().variants.get(1).payload.get(0);
                int n = ((Type.EnumT) st.elem()).decl().variants.size();
                if (n < 64 && bits >>> n != 0 || Long.bitCount(bits) > st.cap()) yield option(null);
                interp.meter.slots(st.cap());
                Object[] out = new Object[st.cap()];
                int k = 0;
                for (int tag = 0; tag < n; tag++) if ((bits >>> tag & 1) != 0) out[k++] = new EnumV(tag, new Object[0]);
                yield option(new ListV(out, k));
            }
            case IS_SUBSET -> {
                Type.SetT st = (Type.SetT) args.get(0).expr().type;
                ListV a = (ListV) interp.eval(args.get(0).expr(), slots);
                ListV b = (ListV) interp.eval(args.get(1).expr(), slots);
                int j = 0;
                for (int i = 0; i < a.len; i++) {
                    int cmp = 1;
                    while (j < b.len) {
                        interp.meter.elements(1);
                        cmp = Stdlib.compare(b.items[j], a.items[i], st.elem(), interp.meter);
                        if (cmp >= 0) break;
                        j++;
                    }
                    if (cmp != 0) yield false;
                    j++;
                }
                yield true;
            }
            case FOLD -> {
                Object xs = interp.eval(args.get(0).expr(), slots);
                Object acc = Values.coerce(interp.owned(args.get(1).expr(), slots), c.type, interp.meter);
                Object[] items = items(xs);
                int n = length(xs);
                for (int i = 0; i < n; i++) {
                    interp.meter.elements(1);
                    acc = apply(c, acc, items[i]);
                }
                yield acc;
            }
            case TRANSFORM -> {
                Object xs = interp.eval(args.get(0).expr(), slots);
                Object[] items = items(xs);
                int n = length(xs);
                interp.meter.slots(items.length);
                Object[] out = new Object[items.length];
                for (int i = 0; i < n; i++) {
                    interp.meter.elements(1);
                    out[i] = apply(c, items[i]);
                }
                yield xs instanceof ListV ? new ListV(out, n) : new ArrV(out);
            }
            case ZIP -> {
                Object a = interp.eval(args.get(0).expr(), slots);
                Object b = interp.eval(args.get(1).expr(), slots);
                Object[] xa = items(a);
                Object[] xb = items(b);
                int n = Math.min(length(a), length(b));
                int cap = ((Type.ListT) c.type).cap();
                interp.meter.slots(cap);
                Object[] out = new Object[cap];
                for (int i = 0; i < n; i++) {
                    interp.meter.elements(1);
                    out[i] = new StructV(new Object[] {Values.copy(xa[i], interp.meter), Values.copy(xb[i], interp.meter)});
                }
                yield new ListV(out, n);
            }
            case ABS_DIFF -> {
                Object a = interp.eval(args.get(0).expr(), slots);
                Object b = interp.eval(args.get(1).expr(), slots);
                if (Type.isFloat(c.type)) yield Interpreter.round(Math.abs((Double) a - (Double) b), c.type);
                PrimKind k = Type.kind(c.type);
                java.math.BigInteger d = IntOps.toBig(k, (Long) a).subtract(IntOps.toBig(k, (Long) b)).abs();
                if (k.signed && d.bitLength() > k.bits - 1) throw IntOps.overflow(c.span, k, "abs_diff");
                yield d.longValue();
            }
            case SIGN -> {
                Object v = interp.eval(args.get(0).expr(), slots);
                if (Type.isFloat(c.type)) {
                    double d = (Double) v;
                    yield d > 0 ? 1.0 : d < 0 ? -1.0 : d;
                }
                long x = (Long) v;
                yield x == 0 ? 0L : Type.kind(c.type).signed && x < 0 ? -1L : 1L;
            }
            case POW_MOD -> Stdlib.powMod(Type.kind(c.type), num(c, 0, slots), num(c, 1, slots), num(c, 2, slots), c.span, interp.meter);
            default -> runBuiltin4(c, slots);
        };
    }

    Object runBuiltin4(Call c, Object[] slots) {
        List<Arg> args = c.args;
        return switch (c.builtin) {
            case MEAN, MEDIAN, VARIANCE, STDDEV -> {
                Object xs = interp.eval(args.get(0).expr(), slots);
                Object[] items = items(xs);
                int n = nonEmpty(c, xs);
                PrimKind k = Type.kind(Type.elementOf(args.get(0).expr().type));
                double[] d = new double[n];
                for (int i = 0; i < n; i++) d[i] = Stdlib.toF64(k, items[i]);
                interp.meter.elements(n);
                if (c.builtin == Builtin.MEDIAN) {
                    interp.meter.elements((long) n * (64 - Long.numberOfLeadingZeros(n)));
                    yield Stdlib.median(d);
                }
                double mean = Stdlib.mean(d);
                if (c.builtin == Builtin.MEAN) yield mean;
                interp.meter.elements(n);
                double v = Stdlib.variance(d, mean);
                yield c.builtin == Builtin.VARIANCE ? v : Math.sqrt(v);
            }
            case RANDOM_U64, RANDOM_INT, RANDOM_F64 -> {
                Interpreter.Ref rng = interp.ref(args.get(0).expr(), slots);
                long[] state = {(Long) rng.get()};
                Object r;
                if (c.builtin == Builtin.RANDOM_INT) {
                    long lo = (Long) interp.eval(args.get(1).expr(), slots);
                    long hi = (Long) interp.eval(args.get(2).expr(), slots);
                    if (lo > hi) throw new Trap(Code.R0013, c.span, "random_int() needs lo <= hi, found lo " + lo + " and hi " + hi);
                    r = Stdlib.randomInt(state, lo, hi);
                } else {
                    long x = Stdlib.nextRandom(state);
                    r = c.builtin == Builtin.RANDOM_U64 ? (Object) x : (Object) ((x >>> 11) * 0x1.0p-53);
                }
                rng.set(state[0]);
                yield r;
            }
            case SHUFFLE -> {
                Object xs = interp.ref(args.get(0).expr(), slots).get();
                Interpreter.Ref rng = interp.ref(args.get(1).expr(), slots);
                long[] state = {(Long) rng.get()};
                Stdlib.shuffle(xs, state, interp.meter);
                rng.set(state[0]);
                yield null;
            }
            case GROUP_DIGITS -> {
                long n = (Long) interp.eval(args.get(0).expr(), slots);
                byte[] sep = Stdlib.pattern(interp.eval(args.get(1).expr(), slots), interp.meter);
                yield interp.text(c, Codecs.groupDigits(IntOps.toString(Type.kind(args.get(0).expr().type), n), sep));
            }
            case SEAL -> {
                Object v = interp.owned(args.get(0).expr(), slots);
                yield new StructV(new Object[] {Values.coerce(v, ((Type.StructT) c.type).decl().fields.get(0).type, interp.meter)});
            }
            case TRUST -> {
                Expr x = args.get(0).expr();
                Object v = interp.eval(x, slots);
                yield Interpreter.stored(x) ? Values.copy(v, interp.meter) : v;
            }
            case DECLASSIFY -> {
                Expr s = args.get(0).expr();
                Object v = ((StructV) interp.eval(s, slots)).fields[0];
                yield Interpreter.stored(s) ? Values.copy(v, interp.meter) : v;
            }
            case SECRET_EQ -> {
                StrV a = secretText(interp.eval(args.get(0).expr(), slots));
                StrV b = secretText(interp.eval(args.get(1).expr(), slots));
                // Charged by capacity, not length: the steps a call reports must not tell how long a secret is.
                interp.meter.bytes(Math.max(a.b.length, b.b.length));
                yield Codecs.constantTimeEquals(Arrays.copyOf(a.b, a.len), Arrays.copyOf(b.b, b.len));
            }
            case HMAC_SHA256 -> {
                StrV key = secretText(interp.eval(args.get(0).expr(), slots));
                byte[] in = Codecs.bytesOf(interp.eval(args.get(1).expr(), slots));
                interp.meter.bytes(key.b.length + in.length + 192);
                yield new StrV(Codecs.hmacSha256(Arrays.copyOf(key.b, key.len), in), 64);
            }
            case BASE64_ENCODE, HEX_ENCODE, URL_ENCODE, SHA256, CRC32 -> {
                Object v = interp.eval(args.get(0).expr(), slots);
                byte[] in = Codecs.bytesOf(v);
                interp.meter.bytes(in.length);
                yield switch (c.builtin) {
                    case BASE64_ENCODE -> interp.text(c, Codecs.base64Encode(in));
                    case HEX_ENCODE -> interp.text(c, Codecs.hexEncode(in));
                    case URL_ENCODE -> interp.text(c, Codecs.urlEncode((StrV) v));
                    case SHA256 -> new StrV(Codecs.sha256(in), 64);
                    default -> Codecs.crc32(in);
                };
            }
            case BASE64_DECODE, HEX_DECODE, URL_DECODE -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                interp.meter.bytesOneByOne(s.len);
                byte[] out = switch (c.builtin) {
                    case BASE64_DECODE -> Codecs.base64Decode(s);
                    case HEX_DECODE -> Codecs.hexDecode(s);
                    default -> Codecs.urlDecode(s);
                };
                if (out == null) yield option(null);
                int cap = ((Type.Str) ((Type.EnumT) c.type).decl().variants.get(1).payload.get(0)).cap();
                yield option(new StrV(Arrays.copyOf(out, cap), out.length));
            }
            case IS_LEAP_YEAR -> Codecs.isLeapYear((Long) interp.eval(args.get(0).expr(), slots));
            case DAYS_IN_MONTH -> {
                long y = (Long) interp.eval(args.get(0).expr(), slots);
                long m = (Long) interp.eval(args.get(1).expr(), slots);
                if (m < 1 || m > 12) throw new Trap(Code.R0013, c.span, "days_in_month() needs a month from 1 to 12, found " + m);
                yield Codecs.daysInMonth(y, m);
            }
            case ADD_MONTHS -> {
                long z = (Long) interp.eval(args.get(0).expr(), slots);
                long n = (Long) interp.eval(args.get(1).expr(), slots);
                long r = Codecs.addMonths(days(c, z), n);
                if (r == Long.MIN_VALUE) throw new Trap(Code.R0013, c.span, "add_months() of " + n + " months leaves the years 1 to 9999");
                yield r;
            }
            case FORMAT_DATE -> {
                long z = days(c, (Long) interp.eval(args.get(0).expr(), slots));
                interp.meter.bytes(10);
                yield new StrV(Codecs.formatDate(z), 10);
            }
            case FORMAT_DATETIME -> {
                long t = (Long) interp.eval(args.get(0).expr(), slots);
                StrV zone = args.size() == 2 ? (StrV) interp.eval(args.get(1).expr(), slots) : null;
                seconds(c, t);
                if (zone == null) {
                    interp.meter.bytes(20);
                    yield new StrV(Codecs.formatDateTime(t), 20);
                }
                int z = zone(c, zone);
                if (z < 0) {
                    throw new Trap(Code.R0013, c.span, "format_datetime() has no time zone named \"" + new String(zone.b, 0, zone.len,
                        StandardCharsets.UTF_8) + "\"");
                }
                long off = TimeZones.offset(z, t);
                if (t + off < Codecs.MIN_SECONDS || t + off > Codecs.MAX_SECONDS) {
                    throw new Trap(Code.R0013, c.span, "format_datetime() needs a time in the years 1 to 9999 on the clock of the "
                        + "zone, and " + t + " is " + (t + off) + " there");
                }
                byte[] out = Arrays.copyOf(Codecs.formatDateTime(t + off), 28);
                int n = 20;
                if (off != 0) {
                    long a = Math.abs(off);
                    out[19] = (byte) (off < 0 ? '-' : '+');
                    twoDigits(out, 20, a / 3600);
                    out[22] = ':';
                    twoDigits(out, 23, a / 60 % 60);
                    n = 25;
                    if (a % 60 != 0) {
                        out[25] = ':';
                        twoDigits(out, 26, a % 60);
                        n = 28;
                    }
                }
                interp.meter.bytes(n);
                yield new StrV(out, n);
            }
            case UTC_OFFSET, FROM_LOCAL -> {
                long t = (Long) interp.eval(args.get(0).expr(), slots);
                StrV zone = (StrV) interp.eval(args.get(1).expr(), slots);
                seconds(c, t);
                int z = zone(c, zone);
                if (z < 0) yield option(null);
                yield option(c.builtin == Builtin.UTC_OFFSET ? TimeZones.offset(z, t) : TimeZones.fromLocal(z, t));
            }
            case PARSE_DATETIME -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                interp.meter.bytes(Math.min(s.len, 64));
                long t = Codecs.parseDateTime(s);
                yield option(t == Long.MIN_VALUE ? null : t);
            }
            case NEXT_PERMUTATION -> {
                Object xs = interp.ref(args.get(0).expr(), slots).get();
                yield Stdlib.nextPermutation(xs, args.get(0).expr().type, interp.meter);
            }
            case NEXT_COMBINATION -> {
                Object idx = interp.ref(args.get(0).expr(), slots).get();
                long n = (Long) interp.eval(args.get(1).expr(), slots);
                Object[] items = items(idx);
                int k = length(idx);
                if (n < 0 || k > n) {
                    throw new Trap(Code.R0013, c.span, "next_combination() needs 0 <= len(idx) <= n, found " + k + " positions and n " + n);
                }
                interp.meter.elements(k);
                for (int i = k - 1; i >= 0; i--) {
                    if ((Long) items[i] < n - k + i) {
                        items[i] = (Long) items[i] + 1;
                        for (int j = i + 1; j < k; j++) items[j] = (Long) items[j - 1] + 1;
                        yield true;
                    }
                }
                for (int j = 0; j < k; j++) items[j] = (long) j;
                yield false;
            }
            case UNIQUE -> {
                Stdlib.unique(interp.ref(args.get(0).expr(), slots).get(), args.get(0).expr().type, interp.meter);
                yield null;
            }
            case FREQUENCIES -> {
                Object xs = interp.eval(args.get(0).expr(), slots);
                Type.MapT mt = (Type.MapT) c.type;
                yield Stdlib.frequencies(xs, mt, c.span, interp.meter);
            }
            case FIRST, LAST -> {
                Object xs = interp.eval(args.get(0).expr(), slots);
                int n = length(xs);
                if (n == 0) yield option(null);
                yield option(Values.copy(Interpreter.element(xs, c.builtin == Builtin.FIRST ? 0 : n - 1), interp.meter));
            }
            case IS_ASCII -> {
                Object v = interp.eval(args.get(0).expr(), slots);
                if (v instanceof StrV str) {
                    interp.meter.bytes(str.len);
                    for (int i = 0; i < str.len; i++) if (str.b[i] < 0) yield false;
                    yield true;
                }
                yield (Long) v < 128;
            }
            case EQ_IGNORE_CASE -> {
                StrV a = (StrV) interp.eval(args.get(0).expr(), slots);
                StrV b = (StrV) interp.eval(args.get(1).expr(), slots);
                interp.meter.bytesOneByOne((long) a.len + b.len);
                yield Stdlib.eqIgnoreCase(a, b);
            }
            case CAPITALIZE -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                interp.meter.bytesOneByOne(s.len);
                StrV r = Stdlib.mapCase(s, 2);
                yield new StrV(Arrays.copyOf(r.b, ((Type.Str) c.type).cap()), r.len);
            }
            case ASSERT_EQ -> throw new IllegalStateException("assert_eq is an assert statement");
            case PANIC -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                ByteArrayOutputStream msg = new ByteArrayOutputStream();
                msg.writeBytes(Interpreter.utf8("panic: "));
                msg.write(s.b, 0, s.len);
                throw new Trap(Code.R0010, c.span, msg.toByteArray());
            }
            default -> runBuiltin5(c, slots);
        };
    }

    /** The builtins for money, the web, fitting text, statistics, dates and the rest of the math. */
    Object runBuiltin5(Call c, Object[] slots) {
        List<Arg> args = c.args;
        switch (c.builtin) {
            case DIV_ROUND -> {
                return Money.divRound(Type.kind(c.type), num(c, 0, slots), num(c, 1, slots), c.span);
            }
            case ALLOCATE -> {
                long total = num(c, 0, slots);
                Object ws = interp.eval(args.get(1).expr(), slots);
                Object[] items = items(ws);
                int n = length(ws);
                long[] w = new long[n];
                for (int i = 0; i < n; i++) w[i] = (Long) items[i];
                long[] parts = Money.allocate(total, w, c.span, interp.meter);
                Object[] out = new Object[((Type.ListT) c.type).cap()];
                for (int i = 0; i < n; i++) out[i] = parts[i];
                interp.meter.slots(out.length);
                return new ListV(out, n);
            }
            case PARSE_DECIMAL -> {
                StrV s = (StrV) interp.evalRead(args.get(0).expr(), slots);
                int places = Money.places(c.name, Type.kind(args.get(1).expr().type), num(c, 1, slots), c.span);
                return option(Money.parseDecimal(s, places, interp.meter));
            }
            case FORMAT_DECIMAL -> {
                PrimKind k = Type.kind(args.get(0).expr().type);
                long n = num(c, 0, slots);
                int places = Money.places(c.name, Type.kind(args.get(1).expr().type), num(c, 1, slots), c.span);
                return interp.text(c, Money.formatDecimal(k, n, places));
            }
            case PERCENTILE, MODE -> {
                Object xs = interp.eval(args.get(0).expr(), slots);
                Object[] items = items(xs);
                int n = length(xs);
                PrimKind k = Type.kind(Type.elementOf(args.get(0).expr().type));
                double p = c.builtin == Builtin.PERCENTILE ? (Double) interp.eval(args.get(1).expr(), slots) : 0.0;
                nonEmpty(c, xs);
                interp.meter.elements((long) n * (65 - Long.numberOfLeadingZeros(n)));
                if (c.builtin == Builtin.MODE) {
                    long[] v = new long[n];
                    for (int i = 0; i < n; i++) v[i] = (Long) items[i];
                    return Stdlib.mode(v, k == PrimKind.U64);
                }
                if (!(p >= 0.0 && p <= 100.0)) {
                    throw new Trap(Code.R0013, c.span, "percentile() needs a percentile from 0.0 to 100.0, found "
                        + Format.formatFloat(p));
                }
                double[] d = new double[n];
                for (int i = 0; i < n; i++) d[i] = Stdlib.toF64(k, items[i]);
                return Stdlib.percentile(d, p);
            }
            case HYPOT -> {
                double x = (Double) interp.eval(args.get(0).expr(), slots);
                double y = (Double) interp.eval(args.get(1).expr(), slots);
                interp.meter.units(Meter.FLOAT_MATH);
                return Interpreter.round(FloatMath.hypot(x, y), c.type);
            }
            case CBRT, TANH -> {
                double x = (Double) interp.eval(args.get(0).expr(), slots);
                interp.meter.units(Meter.FLOAT_MATH);
                return Interpreter.round(c.builtin == Builtin.CBRT ? FloatMath.cbrt(x) : FloatMath.tanh(x), c.type);
            }
            case URL_SCHEME, URL_HOST, URL_PATH -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                return option(WebText.urlPart(s, c.builtin == Builtin.URL_SCHEME ? 0 : c.builtin == Builtin.URL_HOST ? 1 : 2, interp.meter));
            }
            case URL_PORT -> {
                return option(WebText.urlPort((StrV) interp.eval(args.get(0).expr(), slots), interp.meter));
            }
            case QUERY_GET, JSON_GET -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                StrV key = (StrV) interp.eval(args.get(1).expr(), slots);
                return option(c.builtin == Builtin.QUERY_GET ? WebText.queryGet(s, key, interp.meter) : WebText.jsonGet(s, key, interp.meter));
            }
            case HTML_ESCAPE, CSV_FIELD -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                interp.meter.bytes(s.len);
                if (c.builtin == Builtin.HTML_ESCAPE) return interp.text(c, WebText.htmlEscape(s));
                long sep = args.size() == 2 ? num(c, 1, slots) : ',';
                return interp.text(c, WebText.csvField(s, (int) sep));
            }
            case BASE64URL_ENCODE -> {
                byte[] in = Codecs.bytesOf(interp.eval(args.get(0).expr(), slots));
                interp.meter.bytes(in.length);
                return interp.text(c, WebText.base64UrlEncode(in));
            }
            case BASE64URL_DECODE -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                interp.meter.bytesOneByOne(s.len);
                byte[] out = WebText.base64UrlDecode(s);
                if (out == null) return option(null);
                return option(new StrV(Arrays.copyOf(out, s.b.length), out.length));
            }
            case TRUNCATE -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                long max = num(c, 1, slots);
                PrimKind mk = Type.kind(args.get(1).expr().type);
                StrV suffix = args.size() == 3 ? (StrV) interp.eval(args.get(2).expr(), slots) : new StrV(new byte[0], 0);
                if (mk == PrimKind.U64 && max < 0) max = Long.MAX_VALUE;
                if (max < suffix.len) {
                    throw new Trap(Code.R0013, c.span, "truncate() needs at least len(suffix), " + suffix.len + ", bytes, found "
                        + IntOps.toString(mk, max));
                }
                interp.meter.bytes(s.b.length);
                int keep = WebText.truncateKeep(s, max, suffix.len);
                byte[] out = Arrays.copyOf(s.b, s.b.length);
                if (keep == s.len) return new StrV(out, s.len);
                Arrays.fill(out, keep, out.length, (byte) 0);
                System.arraycopy(suffix.b, 0, out, keep, suffix.len);
                return new StrV(out, keep + suffix.len);
            }
            case COLLAPSE_SPACE -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                interp.meter.bytes(s.b.length);
                return WebText.collapseSpace(s);
            }
            case PARSE_TIME -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                interp.meter.bytes(Math.min(s.len, 8));
                long t = Stdlib.parseTime(s);
                return option(t == Long.MIN_VALUE ? null : t);
            }
            case DAY_OF_YEAR -> {
                return Stdlib.dayOfYear(days(c, num(c, 0, slots)));
            }
            case ISO_WEEK -> {
                long[] yw = Stdlib.isoWeek(days(c, num(c, 0, slots)));
                interp.meter.elements(1);
                return new StructV(new Object[] {yw[0], yw[1]});
            }
            default -> {
                return runBuiltin6(c, slots);
            }
        }
    }

    /** The payload type of the Option that a call returns. */
    static Type optionPayload(Call c) {
        return ((Type.EnumT) c.type).decl().variants.get(1).payload.get(0);
    }

    /** The integer of kind k whose bytes are data[i..i+size], little-endian if le, as read_le and read_be read it. */
    Object readBytes(Call c, boolean le, Object[] slots) {
        Object data = interp.eval(c.args.get(0).expr(), slots);
        long i = num(c, 1, slots);
        PrimKind ik = Type.kind(c.args.get(1).expr().type);
        PrimKind k = Type.kind(c.type);
        int size = k.bits / 8;
        int len = length(data);
        // A u64 position past i64.MAX is negative here, and as far out of range.
        if (i < 0 || i > len - size) {
            throw new Trap(Code.R0003, c.span, c.name + "() reads " + size + " bytes from position " + IntOps.toString(ik, i)
                + ", but the data has " + len);
        }
        interp.meter.bytes(size);
        long v = 0;
        for (int j = 0; j < size; j++) {
            long b = byteAt(data, (int) i + (le ? size - 1 - j : j));
            v = v << 8 | b;
        }
        return IntOps.truncate(k, v);
    }

    /** The byte at position i of a str, or of an array or list of u8. */
    static long byteAt(Object data, int i) {
        if (data instanceof StrV s) return s.b[i] & 0xff;
        Object[] items = data instanceof ListV l ? l.items : ((ArrV) data).items;
        return (Long) items[i] & 0xff;
    }

    Object runBuiltin6(Call c, Object[] slots) {
        List<Arg> args = c.args;
        switch (c.builtin) {
            case SHA1, SHA512 -> {
                byte[] in = Codecs.bytesOf(interp.eval(args.get(0).expr(), slots));
                interp.meter.bytes(in.length + 128);
                byte[] hex = Toolkit.hex(Toolkit.sha(c.builtin == Builtin.SHA1 ? "SHA-1" : "SHA-512", in));
                return new StrV(hex, hex.length);
            }
            case HMAC_SHA1, HMAC_SHA512 -> {
                StrV key = secretText(interp.eval(args.get(0).expr(), slots));
                byte[] in = Codecs.bytesOf(interp.eval(args.get(1).expr(), slots));
                interp.meter.bytes(key.b.length + in.length + 384);
                byte[] hex = Toolkit.hex(Toolkit.hmac(c.builtin == Builtin.HMAC_SHA1 ? "SHA-1" : "SHA-512",
                    Arrays.copyOf(key.b, key.len), in));
                return new StrV(hex, hex.length);
            }
            case TOTP -> {
                StrV key = secretText(interp.eval(args.get(0).expr(), slots));
                long t = num(c, 1, slots);
                // Charged by capacity, not length, as secret_eq is: the steps must not tell how long the key is.
                interp.meter.bytes(key.b.length + 192);
                if (t < 0) throw new Trap(Code.R0013, c.span, "totp() needs a time of 0 or more, found " + t);
                byte[] code = Toolkit.totp(key.b, key.len, t);
                if (code == null) throw new Trap(Code.R0013, c.span, "totp() needs the key as Base32 text of at least one byte");
                return new StrV(code, 6);
            }
            case BASE32_ENCODE -> {
                byte[] in = Codecs.bytesOf(interp.eval(args.get(0).expr(), slots));
                interp.meter.bytes(in.length);
                return interp.text(c, Toolkit.base32Encode(in));
            }
            case BASE32_DECODE -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                interp.meter.bytesOneByOne(s.len);
                byte[] out = Toolkit.base32Decode(s.b, s.len);
                if (out == null) return option(null);
                return option(new StrV(Arrays.copyOf(out, s.b.length), out.length));
            }
            case IS_IP, IS_PUBLIC_IP, IS_UUID -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                interp.meter.bytes(Math.min(s.len, 64));
                return switch (c.builtin) {
                    case IS_IP -> Toolkit.parseIp(s.b, s.len) != null;
                    case IS_PUBLIC_IP -> Toolkit.isPublicIp(s.b, s.len);
                    default -> Toolkit.isUuid(s.b, s.len);
                };
            }
            case CIDR_CONTAINS -> {
                StrV net = (StrV) interp.eval(args.get(0).expr(), slots);
                StrV ip = (StrV) interp.eval(args.get(1).expr(), slots);
                interp.meter.bytes(Math.min(net.len, 64) + Math.min(ip.len, 64));
                byte[] parsed = Toolkit.parseCidr(net.b, net.len);
                if (parsed == null) {
                    throw new Trap(Code.R0013, c.span, "cidr_contains() needs a network such as 10.0.0.0/8 or fd00::/8");
                }
                return Toolkit.cidrContains(parsed, ip.b, ip.len);
            }
            case GLOB_MATCH -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                StrV p = (StrV) interp.eval(args.get(1).expr(), slots);
                interp.meter.bytes(Math.min(p.len, Toolkit.GLOB_MAX + 1));
                Toolkit.Glob g = Toolkit.compileGlob(p.b, p.len);
                if (g.problem() != null) throw new Trap(Code.R0013, c.span, "glob_match() pattern is not valid: " + g.problem());
                interp.meter.units(8L * s.len * (g.kind().length + 1));
                return Toolkit.globMatch(g, s.b, s.len);
            }
            case EDIT_DISTANCE -> {
                StrV a = (StrV) interp.eval(args.get(0).expr(), slots);
                StrV b = (StrV) interp.eval(args.get(1).expr(), slots);
                interp.meter.units(8L * (a.len + 1) * (b.len + 1));
                return Toolkit.editDistance(a.b, a.len, b.b, b.len);
            }
            case UUID_V5 -> {
                StrV ns = (StrV) interp.eval(args.get(0).expr(), slots);
                byte[] name = Codecs.bytesOf(interp.eval(args.get(1).expr(), slots));
                interp.meter.bytes(name.length + 128);
                if (!Toolkit.isUuid(ns.b, ns.len)) throw new Trap(Code.R0013, c.span, "uuid_v5() needs a UUID as its namespace");
                return new StrV(Toolkit.uuidV5(ns.b, name), 36);
            }
            case JSON_LEN -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                StrV p = (StrV) interp.eval(args.get(1).expr(), slots);
                long n = WebText.jsonLen(s, p, interp.meter);
                return option(n < 0 ? null : n);
            }
            case JSON_KEYS -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                StrV p = (StrV) interp.eval(args.get(1).expr(), slots);
                Type.ListT lt = (Type.ListT) optionPayload(c);
                int kcap = ((Type.Str) lt.elem()).cap();
                List<byte[]> keys = WebText.jsonKeys(s, p, kcap, lt.cap(), interp.meter);
                if (keys == null) return option(null);
                interp.meter.slots(lt.cap());
                Object[] items = new Object[lt.cap()];
                for (int i = 0; i < keys.size(); i++) {
                    interp.meter.bytes(kcap);
                    items[i] = new StrV(Arrays.copyOf(keys.get(i), kcap), keys.get(i).length);
                }
                return option(new ListV(items, keys.size()));
            }
            case QUERY_SET -> {
                StrV url = (StrV) interp.eval(args.get(0).expr(), slots);
                StrV key = (StrV) interp.eval(args.get(1).expr(), slots);
                StrV value = (StrV) interp.eval(args.get(2).expr(), slots);
                byte[] out = WebText.querySet(url, key, value, interp.meter);
                if (out == null) throw new Trap(Code.R0013, c.span, "query_set() needs a URL, as url_scheme reads one");
                return interp.text(c, out);
            }
            case URL_JOIN -> {
                StrV base = (StrV) interp.eval(args.get(0).expr(), slots);
                StrV ref = (StrV) interp.eval(args.get(1).expr(), slots);
                byte[] out = WebText.urlJoin(base, ref, interp.meter);
                if (out == null) return option(null);
                return option(new StrV(Arrays.copyOf(out, ((Type.Str) optionPayload(c)).cap()), out.length));
            }
            case PARSE_DURATION -> {
                StrV s = (StrV) interp.eval(args.get(0).expr(), slots);
                interp.meter.bytes(s.len);
                long[] out = new long[1];
                return option(Toolkit.parseDuration(s.b, s.len, out) ? (Object) out[0] : null);
            }
            case FORMAT_DURATION -> {
                return interp.text(c, Toolkit.formatDuration(num(c, 0, slots)));
            }
            case FORMAT_TIME -> {
                long t = num(c, 0, slots);
                if (t < 0 || t >= 86400) throw new Trap(Code.R0013, c.span, "format_time() needs 0 to 86399 seconds, found " + t);
                return new StrV(Toolkit.formatTime(t), 8);
            }
            case TRY_CONVERT -> {
                Expr x = args.get(0).expr();
                Object v = interp.eval(x, slots);
                Type to = optionPayload(c);
                if (to instanceof Type.Str st) {
                    StrV s = (StrV) v;
                    if (s.len > st.cap()) return option(null);
                    interp.meter.bytes(st.cap());
                    return option(new StrV(Arrays.copyOf(s.b, st.cap()), s.len));
                }
                if (to instanceof Type.ListT lt) {
                    ListV l = (ListV) v;
                    if (l.len > lt.cap()) return option(null);
                    interp.meter.slots(lt.cap());
                    interp.meter.elements(l.len);
                    Object[] items = new Object[lt.cap()];
                    for (int i = 0; i < l.len; i++) items[i] = Values.copy(l.items[i], interp.meter);
                    return option(new ListV(items, l.len));
                }
                try {
                    return option(interp.convert(new Convert(c.span, Type.kind(to), x), v));
                } catch (Trap t) {
                    if (t.code != Code.R0009) throw t;
                    return option(null);
                }
            }
            case SWAP_BYTES -> {
                PrimKind k = Type.kind(c.type);
                long v = num(c, 0, slots);
                long r = 0;
                for (int j = 0; j < k.bits / 8; j++) r = r << 8 | (v >>> (8 * j) & 0xff);
                return IntOps.truncate(k, r);
            }
            case READ_LE, READ_BE -> {
                return readBytes(c, c.builtin == Builtin.READ_LE, slots);
            }
            case PUSH_LE, PUSH_BE -> {
                Object container = interp.ref(args.get(0).expr(), slots).get();
                Expr x = args.get(1).expr();
                long v = (Long) interp.eval(x, slots);
                int size = Type.kind(x.type).bits / 8;
                boolean le = c.builtin == Builtin.PUSH_LE;
                int len = length(container);
                int cap = container instanceof StrV s ? s.b.length : ((ListV) container).items.length;
                if (size > cap - len) {
                    throw new Trap(Code.R0004, c.span, c.name + "() adds " + size + " bytes to " + len + " of capacity " + cap,
                        TrapHints.extendFull(interp.text(args.get(0).expr().span)));
                }
                interp.meter.bytes(size);
                for (int j = 0; j < size; j++) {
                    long b = v >>> (8 * (le ? j : size - 1 - j)) & 0xff;
                    if (container instanceof StrV s) {
                        s.b[s.len++] = (byte) b;
                    } else {
                        ListV l = (ListV) container;
                        l.items[l.len++] = b;
                    }
                }
                return null;
            }
            default -> throw new IllegalStateException(c.builtin.name);
        }
    }

    /** Option.Some(v), or Option.None for null. */
    static EnumV option(Object v) {
        return v == null ? new EnumV(0, new Object[0]) : new EnumV(1, new Object[] {v});
    }

    /**
     * Calls the function passed to a builtin such as any or sort_by (c.fnArg) with the given elements, and returns its
     * result. Like a call written in the program, it is charged where it is made.
     */
    boolean test(Call c, Object... values) {
        return (Boolean) apply(c, values);
    }

    /**
     * Whether a comes before b in a heap: by the function passed to heap_push or heap_pop, or else in the order of sort.
     * Each comparison costs an element, as a probe of sort_by does.
     */
    boolean heapBefore(Call c, Object a, Object b, Type elem) {
        interp.meter.elements(1);
        return c.fnArg != null || c.fnArgLocal != null ? test(c, a, b) : Stdlib.compare(a, b, elem, interp.meter) < 0;
    }

    /** Calls the function passed to fold or transform (c.fnArg) with the given values, and returns its result. */
    Object apply(Call c, Object... values) {
        FnDecl f = c.fnArg != null ? c.fnArg : interp.fnArgValue;
        Object[] a = new Object[f.locals.size()];
        for (int i = 0, n = f.params.size(); i < n; i++) a[i] = Values.coerce(values[i], f.paramVars.get(i).type, interp.meter);
        Span caller = interp.meter.at();
        Object result = interp.invokeIn(f, a, c.span);
        interp.meter.at(caller);
        return result;
    }

    /**
     * Whether min or max of a and b is b: b < a or b > a, so that a NaN, or an equal value, gives a, as in the C
     * backend.
     */
    static boolean takesSecond(Builtin which, Type t, Object a, Object b) {
        boolean min = which == Builtin.MIN;
        return Type.isFloat(t) ? (min ? (Double) b < (Double) a : (Double) b > (Double) a)
            : Integer.signum(IntOps.compareAny(Type.kind(t), b, a)) == (min ? -1 : 1);
    }

    /** Writes 0 to 99 as two ASCII digits, the same in every locale. */
    private static void twoDigits(byte[] out, int at, long v) {
        out[at] = (byte) ('0' + v / 10);
        out[at + 1] = (byte) ('0' + v % 10);
    }

}
