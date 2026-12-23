package alang.check;

import alang.ast.Ast.*;
import alang.ast.Builtin;
import alang.interp.Format;
import alang.interp.Meter;
import alang.interp.Regex;
import alang.interp.TimeZones;
import alang.interp.Toolkit;
import alang.types.PrimKind;
import alang.types.Type;
import java.util.*;

/**
 * Upper bounds on what the interpreter charges its meter ({@link Meter}), in units ({@link Meter#UNITS_PER_STEP} to a
 * step), for the step bound ({@link StepBound}): what a value of a type costs to copy, compare or write as text, and
 * what a call of each builtin costs at most, from the types of its arguments and result alone. Every value has a
 * capacity, so each is a finite number; {@link #INF} stands for one too large to count.
 *
 * <p>The figures follow the charges in alang.interp, with room to spare: what a builtin does in one pass over its
 * data is charged {@link #PASSES} times what the data weighs. A builtin whose work grows faster than its data (a
 * search for text in text, a sort, a regular expression) has a formula of its own. The interpreter checks each call
 * against its bound when the tests run (system property {@code alang.auditSteps}), so a charge that outgrows its bound
 * fails a test.
 */
final class BuiltinCosts {
    private BuiltinCosts() {}

    /** A cost too large to count: anything at or above it is unbounded. */
    static final long INF = Long.MAX_VALUE;

    /** The units of an element, field or entry handled on its own (Meter.ELEMENT). */
    static final long E = 16;

    /** The units of a step: a statement, or an iteration of a loop. */
    static final long S = Meter.UNITS_PER_STEP;

    /**
     * What one builtin call costs beyond the data it goes through: the work of a call itself, a few elements, or a
     * float function (Meter.FLOAT_MATH, a step).
     */
    static final long CALL = S + 4 * E;

    /** How many times its data's weight a builtin that goes through its data in passes is charged. */
    static final long PASSES = 3;

    /**
     * How many times its data's weight a builtin that handles text a byte at a time is charged: six units a byte
     * (Meter.BYTE_BY_BYTE), or writes text several times as long as what it reads (an escape, a hex digit pair).
     */
    static final long BYTE_PASSES = 8;

    /** The most units writing one float as text costs (Meter.floatText of the smallest subnormal). */
    static final long FLOAT_TEXT = 2816 + 22L * 1075;

    /** The units of writing an integer, or a bool, as text (Meter.INT_TEXT). */
    static final long INT_TEXT = 128;

    /** The units of a value written as JSON (Meter.JSON_WRITE); a float also tries up to 17 digits. */
    static final long JSON_WRITE = 144;

    /** The units of each byte of JSON text read (from_json, json_get, ...): a value, its digits, an exponent's powers. */
    static final long JSON_READ_PER_BYTE = 4096;

    /** The units of a comparison of a sort, besides what comparing the elements costs (Meter.COMPARISON). */
    static final long COMPARISON = 56;

    // ------------------------------------------------------------------ saturating arithmetic

    static long add(long a, long b) {
        long r = a + b;
        return a >= INF - b || r < 0 ? INF : r;
    }

    static long add(long a, long b, long c) {
        return add(add(a, b), c);
    }

    static long add(long a, long b, long c, long d) {
        return add(add(a, b), add(c, d));
    }

    static long mul(long a, long b) {
        if (a == 0 || b == 0) return 0;
        if (a >= INF / b) return INF;
        return a * b;
    }

    static long mul(long a, long b, long c) {
        return mul(mul(a, b), c);
    }

    /** The number of bits of n, at least 1: a bound on log2(n) + 1, how many probes a binary search makes. */
    static long bits(long n) {
        return Math.max(1, 64 - Long.numberOfLeadingZeros(Math.max(n, 1)));
    }

    // ------------------------------------------------------------------ types

    /**
     * What one pass over a value of type t costs at most: copying it, comparing it with another, coercing it to a
     * larger capacity or matching it against a pattern. A number costs nothing on its own; a str its capacity, and
     * a collection a slot for each place it has room for and an element for each element it holds, with the
     * elements' own cost.
     */
    static long weight(Type t) {
        return switch (t) {
            case Type.Prim p -> 0;
            case Type.Str s -> add(E, s.cap());
            case Type.ArrayT a -> add(E, mul(a.len(), add(1 + E, weight(a.elem()))));
            case Type.ListT _, Type.SetT _, Type.DequeT _ -> add(E, mul(Type.capacity(t), add(1 + E, weight(elem(t)))));
            case Type.MapT m -> add(E, mul(m.cap(), add(2 + 2 * E, weight(m.key()), weight(m.value()))));
            case Type.StructT s -> {
                long w = E;
                for (Field f : s.decl().fields) w = add(w, E, weight(f.type));
                yield w;
            }
            case Type.TupleT tt -> {
                long w = E;
                for (Type e : tt.elems()) w = add(w, E, weight(e));
                yield w;
            }
            case Type.EnumT e -> {
                long most = 0;
                for (Variant v : e.decl().variants) {
                    long w = 0;
                    for (Type p : v.payload) w = add(w, E, weight(p));
                    most = Math.max(most, w);
                }
                yield add(E, most);
            }
            default -> E;
        };
    }

    /** What writing a value of type t as text costs at most (print, append, f-strings, pad_left, str[N](x)). */
    static long text(Type t) {
        return switch (t) {
            case Type.Prim p -> p.kind().isFloat ? FLOAT_TEXT : INT_TEXT;
            // Quoted, inside a collection or struct: two units a byte.
            case Type.Str s -> add(E, 2L * s.cap());
            case Type.ArrayT a -> mul(a.len(), add(E, text(a.elem())));
            case Type.ListT _, Type.SetT _, Type.DequeT _ -> mul(Type.capacity(t), add(E, text(elem(t))));
            case Type.MapT m -> mul(m.cap(), add(E, text(m.key()), text(m.value())));
            case Type.StructT s -> {
                long w = 0;
                for (Field f : s.decl().fields) w = add(w, E, text(f.type));
                yield w;
            }
            case Type.TupleT tt -> {
                long w = 0;
                for (Type e : tt.elems()) w = add(w, E, text(e));
                yield w;
            }
            case Type.EnumT e -> {
                long most = 0;
                for (Variant v : e.decl().variants) {
                    long w = 0;
                    for (Type p : v.payload) w = add(w, E, text(p));
                    most = Math.max(most, w);
                }
                yield most;
            }
            default -> INT_TEXT;
        };
    }

    /** What writing a value of type t as JSON costs at most (to_json, and the arguments of a host fn). */
    static long json(Type t) {
        long own = JSON_WRITE;
        return switch (t) {
            case Type.Prim p -> p.kind().isFloat ? add(own, mul(17, FLOAT_TEXT)) : own;
            case Type.Str s -> add(own, s.cap());
            case Type.ArrayT a -> add(own, mul(a.len(), json(a.elem())));
            case Type.ListT _, Type.SetT _, Type.DequeT _ -> add(own, mul(Type.capacity(t), json(elem(t))));
            case Type.MapT m -> add(own, mul(m.cap(), add(json(m.key()), json(m.value()))));
            case Type.StructT s -> {
                long w = own;
                for (Field f : s.decl().fields) w = add(w, json(f.type));
                yield w;
            }
            case Type.TupleT tt -> {
                long w = own;
                for (Type e : tt.elems()) w = add(w, json(e));
                yield w;
            }
            case Type.EnumT e -> {
                long most = 0;
                for (Variant v : e.decl().variants) {
                    long w = 0;
                    for (Type p : v.payload) w = add(w, json(p));
                    most = Math.max(most, w);
                }
                yield add(own, most);
            }
            default -> own;
        };
    }

    /**
     * The most bytes of JSON text a value of type t is written as, by to_json or a host's reply as the interpreter
     * writes it: a str's bytes may each be escaped as \\u00XX, a number has at most 40 digits and signs, a float at
     * most 25 characters.
     */
    static long jsonLength(Type t) {
        return switch (t) {
            case Type.Prim p -> 48;
            case Type.Str s -> add(2, mul(6, s.cap()));
            case Type.ArrayT a -> add(2, mul(a.len(), add(2, jsonLength(a.elem()))));
            case Type.ListT _, Type.SetT _, Type.DequeT _ -> add(2, mul(Type.capacity(t), add(2, jsonLength(elem(t)))));
            case Type.MapT m -> add(2, mul(m.cap(), add(4, jsonLength(m.key()), jsonLength(m.value()))));
            case Type.StructT s -> {
                long w = 2;
                for (Field f : s.decl().fields) w = add(w, add(6, 6L * f.name.length()), jsonLength(f.type));
                yield w;
            }
            case Type.TupleT tt -> {
                long w = 2;
                for (Type e : tt.elems()) w = add(w, 2, jsonLength(e));
                yield w;
            }
            case Type.EnumT e -> {
                long most = 4;
                for (Variant v : e.decl().variants) {
                    long w = add(16, 6L * v.name.length());
                    for (Type p : v.payload) w = add(w, 2, jsonLength(p));
                    most = Math.max(most, w);
                }
                yield most;
            }
            default -> 48;
        };
    }

    /** The largest capacity anywhere in type t, the elements' own included: how many elements a builtin goes through. */
    static long capacity(Type t) {
        long own = switch (t) {
            case Type.Str s -> s.cap();
            case Type.ArrayT a -> a.len();
            case Type.ListT _, Type.SetT _, Type.DequeT _ -> Type.capacity(t);
            case Type.MapT m -> m.cap();
            default -> 0;
        };
        long inner = 0;
        for (Type p : parts(t)) inner = Math.max(inner, capacity(p));
        return Math.max(own, inner);
    }

    private static List<Type> parts(Type t) {
        return switch (t) {
            case Type.ArrayT a -> List.of(a.elem());
            case Type.ListT _, Type.SetT _, Type.DequeT _ -> List.of(elem(t));
            case Type.MapT m -> List.of(m.key(), m.value());
            case Type.StructT s -> s.decl().fields.stream().map(f -> f.type).toList();
            case Type.TupleT tt -> tt.elems();
            case Type.EnumT e -> e.decl().variants.stream().flatMap(v -> v.payload.stream()).toList();
            default -> List.of();
        };
    }

    /** Whether type t holds a str or a collection anywhere. */
    private static boolean holdsData(Type t) {
        return capacity(t) > 0 || t instanceof Type.Str || t instanceof Type.ListT || t instanceof Type.SetT
            || t instanceof Type.DequeT || t instanceof Type.MapT || t instanceof Type.ArrayT;
    }

    /** The element type of a list, set or deque type. */
    private static Type elem(Type t) {
        return Type.elems(t).get(0);
    }

    /** The element type of a collection type (a byte for a str), or t itself. */
    private static Type elementOf(Type t) {
        if (t instanceof Type.Str) return Type.U8;
        if (t instanceof Type.ListT || t instanceof Type.SetT || t instanceof Type.DequeT) return elem(t);
        return t instanceof Type.ArrayT a ? a.elem() : t;
    }

    // ------------------------------------------------------------------ builtins

    /** The builtins that touch one element of the collection they are given, and look it up by a binary search at most. */
    private static final Set<Builtin> ELEMENT_WISE = EnumSet.of(
        Builtin.LEN, Builtin.CAP, Builtin.PUSH, Builtin.POP, Builtin.PUSH_FRONT, Builtin.SWAP, Builtin.FIRST,
        Builtin.LAST, Builtin.READ_LE, Builtin.READ_BE, Builtin.PUSH_LE, Builtin.PUSH_BE, Builtin.GET, Builtin.GET_OR,
        Builtin.FIRST_KEY, Builtin.LAST_KEY, Builtin.FLOOR_KEY, Builtin.CEIL_KEY, Builtin.BINARY_SEARCH,
        Builtin.LOWER_BOUND, Builtin.UPPER_BOUND, Builtin.IS_SOME, Builtin.IS_NONE, Builtin.IS_OK, Builtin.IS_ERR,
        Builtin.UNWRAP_OR, Builtin.OK_OR, Builtin.OK, Builtin.SEAL, Builtin.DECLASSIFY, Builtin.TRUST, Builtin.PUSH_CHAR,
        Builtin.HEAP_PUSH, Builtin.HEAP_POP, Builtin.INSERT, Builtin.REMOVE, Builtin.POP_FRONT);

    /** Of those, the ones that may move every element over by one place: an insert or a removal in the middle. */
    private static final Set<Builtin> SHIFTING = EnumSet.of(Builtin.INSERT, Builtin.REMOVE, Builtin.POP_FRONT);

    /**
     * The builtins that, given text, search it for text, or test each of its bytes against a set of bytes: their work
     * grows with the product of the two lengths.
     */
    private static final Set<Builtin> SEARCHING = EnumSet.of(
        Builtin.CONTAINS, Builtin.INDEX_OF, Builtin.LAST_INDEX_OF, Builtin.COUNT, Builtin.SPLIT, Builtin.TRY_SPLIT,
        Builtin.SPLIT_ONCE, Builtin.RSPLIT_ONCE, Builtin.REPLACE, Builtin.TRIM, Builtin.TRIM_START, Builtin.TRIM_END);

    /** The builtins that handle text a byte at a time, or write text several times longer than they read. */
    private static final Set<Builtin> BYTE_BY_BYTE = EnumSet.of(
        Builtin.HASH, Builtin.EQ_IGNORE_CASE, Builtin.CAPITALIZE, Builtin.BASE64_DECODE, Builtin.HEX_DECODE,
        Builtin.URL_DECODE, Builtin.BASE64URL_DECODE, Builtin.BASE32_DECODE, Builtin.HTML_ESCAPE, Builtin.HTML_UNESCAPE, Builtin.CSV_FIELD,
        Builtin.URL_ENCODE, Builtin.HEX_ENCODE, Builtin.BASE64_ENCODE, Builtin.BASE32_ENCODE, Builtin.BASE64URL_ENCODE,
        Builtin.QUERY_SET, Builtin.URL_JOIN, Builtin.QUERY_GET, Builtin.URL_SCHEME, Builtin.URL_HOST, Builtin.URL_PATH,
        Builtin.URL_PORT);

    /** The builtins that write their arguments as text. */
    private static final Set<Builtin> WRITING = EnumSet.of(
        Builtin.PRINT, Builtin.APPEND, Builtin.CONCAT, Builtin.PAD_LEFT, Builtin.PAD_RIGHT, Builtin.PAD_CENTER);

    /** The builtins whose work may grow with the square of the number of elements: each element against each. */
    private static final Set<Builtin> QUADRATIC = EnumSet.of(
        Builtin.UNIQUE, Builtin.FREQUENCIES, Builtin.ALLOCATE, Builtin.SORT_BY, Builtin.SORT_BY_KEY);

    /** The builtins that sort, or rank, the elements of their first argument. */
    private static final Set<Builtin> SORTING = EnumSet.of(
        Builtin.SORT, Builtin.MEDIAN, Builtin.PERCENTILE, Builtin.MODE, Builtin.SORT_BY, Builtin.SORT_BY_KEY);

    /** The builtins that read JSON text. */
    private static final Set<Builtin> JSON_READING = EnumSet.of(Builtin.FROM_JSON, Builtin.JSON_GET, Builtin.JSON_LEN, Builtin.JSON_KEYS);

    /** The builtins that look up a time zone and read its transitions. */
    private static final Set<Builtin> ZONED = EnumSet.of(Builtin.FORMAT_DATETIME, Builtin.UTC_OFFSET, Builtin.FROM_LOCAL);

    /** The builtins that run a regular expression, and those of them that run it again after each match. */
    private static final Set<Builtin> REGEX = EnumSet.of(
        Builtin.RE_MATCH, Builtin.RE_FIND, Builtin.RE_CAPTURES, Builtin.RE_REPLACE, Builtin.RE_SPLIT, Builtin.RE_GROUP);
    private static final Set<Builtin> REGEX_REPEATED = EnumSet.of(Builtin.RE_REPLACE, Builtin.RE_SPLIT);

    /** The builtins that call the function they are given once for each element, at most. */
    private static final Set<Builtin> EACH = EnumSet.of(
        Builtin.ANY, Builtin.ALL, Builtin.COUNT_IF, Builtin.FIND_INDEX, Builtin.RETAIN, Builtin.FOLD, Builtin.TRANSFORM,
        Builtin.MIN_BY, Builtin.MAX_BY);

    /** The most transitions and rules of any time zone, read once, when a program first looks one up. */
    private static final class Zones {
        static final long MAX_SIZE = TimeZones.maxSize();
    }

    /** The type of argument i of call c, or Void if it has none. */
    private static Type argType(Call c, int i) {
        return i < c.args.size() ? c.args.get(i).expr().type : Type.VOID;
    }

    /**
     * The most a call c of a builtin costs on its own: its arguments are evaluated first, and are not counted here,
     * nor are the calls of the function it is given ({@link #callbacks}). {@code highest[i]} is the largest value
     * argument i can have, an integer one (Long.MAX_VALUE when it is not known): the width of pad_left, the count of
     * repeat.
     */
    static long own(Call c, long[] highest) {
        Builtin b = c.builtin;
        Type first = argType(c, 0);
        long data = weight(c.type);
        for (Arg a : c.args) data = add(data, weight(a.expr().type));
        long n = capacity(c.type);
        for (Arg a : c.args) n = Math.max(n, capacity(a.expr().type));
        boolean anyData = holdsData(c.type) || c.args.stream().anyMatch(a -> holdsData(a.expr().type));
        long cost;
        if (!anyData) {
            // Numbers in, a number (or an Option or tuple of them) out.
            cost = add(CALL, mul(PASSES, data));
        } else if (ELEMENT_WISE.contains(b)) {
            // The collection is not gone through: an element is copied in or out, after a binary search at most.
            long rest = weight(c.type);
            for (int i = 1; i < c.args.size(); i++) rest = add(rest, weight(argType(c, i)));
            Type elem = elementOf(first);
            Type key = first instanceof Type.MapT m ? m.key() : elem;
            cost = add(CALL, mul(PASSES, add(rest, weight(elem))));
            cost = add(cost, mul(2 * (bits(n) + 1), add(2 * E, weight(key), weight(elem))));
            if (SHIFTING.contains(b)) cost = add(cost, mul(3, n));
            if (!holdsData(first)) cost = add(cost, mul(PASSES, weight(first)));
        } else {
            cost = add(CALL, mul(BYTE_BY_BYTE.contains(b) ? BYTE_PASSES : PASSES, data));
        }
        long h = capacity(first);
        long p = capacity(argType(c, 1));
        Type text = b == Builtin.TRY_SPLIT ? argType(c, 1) : first;
        boolean trimSet = b == Builtin.TRIM || b == Builtin.TRIM_START || b == Builtin.TRIM_END;
        if (b == Builtin.TRY_SPLIT) {
            h = capacity(text);
            p = capacity(argType(c, 2));
        }
        if (SEARCHING.contains(b) && text instanceof Type.Str && (!trimSet || c.args.size() == 2)) {
            // Each position of the text that starts like the pattern costs an element and the bytes compared, and a
            // match may start the next search there, another element; replace searches the text twice.
            cost = add(cost, mul(3, add(h, 1), add(2 * E + 2, p)));
            if (b == Builtin.REPLACE) cost = add(cost, mul(2, add(h, 1), add(1, capacity(argType(c, 2)))));
        }
        if (WRITING.contains(b) || b == Builtin.TO_BASE || b == Builtin.GROUP_DIGITS || b == Builtin.FORMAT_DECIMAL
            || b == Builtin.FORMAT_DURATION || b == Builtin.VARIANT_NAME) {
            long written = 0;
            for (Arg a : c.args) written = add(written, text(a.expr().type));
            cost = add(cost, mul(2, written));
        }
        if (b == Builtin.VARIANT_NAME && first instanceof Type.EnumT e) {
            long longest = 0;
            for (Variant v : e.decl().variants) longest = Math.max(longest, v.name.length());
            cost = add(cost, mul(2, longest));
        }
        if (b == Builtin.PAD_LEFT || b == Builtin.PAD_RIGHT || b == Builtin.PAD_CENTER || b == Builtin.REPEAT) {
            // The text is made, up to its widest, before it is found not to fit where it goes.
            long most = highest.length > 1 ? highest[1] : INF;
            if (b == Builtin.REPEAT) most = mul(Math.max(0, most), Math.max(1, capacity(first)));
            cost = add(cost, mul(2, Math.min(Format.MAX_PAD, Math.max(0, most))));
        }
        if (b == Builtin.FIXED || b == Builtin.ROUND) cost = add(cost, FLOAT_TEXT);
        if (b == Builtin.TO_JSON) cost = add(cost, mul(2, json(first)), mul(2, jsonLength(first)));
        if (b == Builtin.POW_MOD) cost = add(cost, 128 * E);
        if (b == Builtin.COMPLEMENT && c.type instanceof Type.SetT st && st.elem() instanceof Type.EnumT e) {
            cost = add(cost, e.decl().variants.size());
        }
        if (SORTING.contains(b)) {
            Type elem = elementOf(first);
            cost = add(cost, mul(add(n, 1), bits(n) + 1, add(COMPARISON + 4 * E, mul(2, weight(elem)))));
        }
        if (QUADRATIC.contains(b)) cost = add(cost, mul(add(n, 1), add(4 * E, data)));
        if (JSON_READING.contains(b)) cost = add(cost, mul(add(h, 1), JSON_READ_PER_BYTE));
        if (ZONED.contains(b)) cost = add(cost, mul(E, 1 + Zones.MAX_SIZE), mul(PASSES, capacity(argType(c, 1))));
        if (b == Builtin.EDIT_DISTANCE) cost = add(cost, mul(8, add(h, 1), add(p, 1)));
        if (b == Builtin.GLOB_MATCH) cost = add(cost, mul(8, add(h, 1), Toolkit.GLOB_MAX + 2));
        if (REGEX.contains(b)) cost = add(cost, regex(c, b == Builtin.RE_GROUP ? 0 : h));
        return cost;
    }

    /**
     * What running the regular expression of call c over a text of at most len bytes costs, as many times as the
     * builtin runs it. A pattern written out is compiled to see its size and whether it has lookarounds or
     * backreferences; any other may be as large as a pattern can be.
     */
    private static long regex(Call c, long len) {
        int at = c.builtin == Builtin.RE_GROUP ? 0 : 1;
        Expr pattern = at < c.args.size() ? c.args.get(at).expr() : null;
        long size = Regex.MAX_PROGRAM;
        boolean looks = true;
        boolean backrefs = true;
        if (pattern instanceof StrLit s) {
            try {
                Regex.Program prog = Regex.compile(s.value, s.value.length, c.builtin == Builtin.RE_CAPTURES);
                size = prog.size();
                looks = prog.hasLookarounds();
                backrefs = prog.backtracks();
            } catch (Regex.BadPattern bad) {
                return 0;  // traps before it runs
            }
        }
        if (c.builtin == Builtin.RE_GROUP) return 0;
        // Each position of the text steps each instruction at most a few times; a lookaround reached there runs its own
        // program over the text from there; backreferences backtrack, comparing what a group captured, a bounded number
        // of times.
        long positions = add(len, 2);
        long threads = mul(positions, 8 * size);
        long steps = backrefs ? add(threads, Regex.MAX_BACKTRACK) : threads;
        long each = add(E, backrefs ? len : 0, looks ? mul(threads, E) : 0);
        long run = mul(steps, each);
        long runs = REGEX_REPEATED.contains(c.builtin) ? positions : 1;
        // Pieces and the replaced text, written as they are found.
        long out = mul(positions, add(2 * E, len, capacity(argType(c, 2))));
        return add(mul(runs, run), out);
    }

    /**
     * How many times call c of a builtin calls the function it is given at most: once for each element, or for each
     * comparison of a sort; 0 for a builtin that is given none.
     */
    static long callbacks(Call c) {
        if (c.fnArg == null && c.fnArgLocal == null) return 0;
        long n = capacity(argType(c, 0));
        if (EACH.contains(c.builtin)) return n;
        if (c.builtin == Builtin.SORT_BY) return mul(n, bits(n) + 1);
        if (c.builtin == Builtin.SORT_BY_KEY) return add(n, mul(n, bits(n) + 1));
        if (c.builtin == Builtin.HEAP_PUSH || c.builtin == Builtin.HEAP_POP) return mul(2, bits(n) + 1);
        // A builtin not listed here that takes a function: count a call for each element, and one more.
        return add(n, 1);
    }

    /** Whether t is an integer type whose values fit a long: the step bound follows the ranges of only those. */
    static boolean narrowInt(Type t) {
        return t instanceof Type.Prim p && p.kind().isInt() && !p.kind().wide() && p.kind() != PrimKind.BOOL;
    }
}
