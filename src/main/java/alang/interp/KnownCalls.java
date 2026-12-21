package alang.interp;

import alang.ast.Ast.*;
import alang.diag.*;
import alang.interp.Values.*;
import alang.types.Type;
import java.util.*;

/**
 * For the checker: what the costly calls of the program's functions it evaluates before the run came to, so that a call
 * met again with the same arguments is not run again. The checker meets the same call often: in an expression it
 * evaluates whole and then part by part when its budget runs out, and in each test that makes it. A function of the
 * program sees nothing but its arguments (there are no global variables, and a plain parameter is a read-only value),
 * so the same arguments give the same result at the same cost, or run out of the budget at the same point.
 *
 * <p>A call met again costs the run what it cost the first time, so the steps it counts, and where its budget runs out,
 * are the same as if it ran again: a call that returned is taken again only where the cost fits in the room left, and one
 * that ran out of its budget only where the room left is the same, when it runs out after the same work. A call that
 * trapped in any other way, or a call of a host fn, of a closure, or with a `mut` or function parameter, always runs.
 * Only where a budget runs out is not kept: the trap is at the call, not inside it, which the checker does not look at,
 * as a budget it sets is no trap of the program's.
 */
public final class KnownCalls {
    /** The units below which a call is not kept: it is quicker to run again than to look up. */
    static final long MIN_COST = 1000 * Meter.UNITS_PER_STEP;

    /** What a call came to: its result (a copy of its own), or null when it ran out of the budget; and its cost. */
    private record Outcome(Object result, long cost, long room) {}

    /** The arguments of a call, compared by value: a deep copy of its own, with its hash. */
    private static final class Key {
        final Object[] args;
        final int hash;

        Key(Object[] args) {
            this.args = args;
            this.hash = hashAll(args, args.length);
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Key k && hash == k.hash && sameAll(args, k.args, args.length);
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }

    /** For each function with a call kept: its calls, by their arguments. */
    private final Map<FnDecl, Map<Key, Outcome>> calls = new HashMap<>();

    /** How many calls were taken instead of run: for the tests. */
    int taken;

    /** Copies and comparisons made here are not work of the run: they charge a meter of their own. */
    private static final Meter FREE = new Meter(0);

    /**
     * Calls f with the frame {@code slots}, whose first slots hold the arguments, as {@link Interpreter#invokeIn} does,
     * or takes what the same call came to before.
     */
    Object call(Interpreter in, FnDecl f, Object[] slots, Span site) {
        Meter meter = in.meter;
        if (!keepable(f) || meter.holding()) return in.invokeIn(f, slots, site);
        int n = f.params.size();
        long room = meter.room();
        Map<Key, Outcome> byArgs = calls.get(f);
        if (byArgs != null && hashable(slots, n)) {
            Outcome o = byArgs.get(new Key(Arrays.copyOf(slots, n)));
            if (o != null && o.result != null && o.cost < room) {
                taken++;
                meter.units(o.cost);
                return Values.copy(o.result, FREE);
            }
            if (o != null && o.result == null && o.room == room) {
                // The same work in the same room: the budget runs out as it did, and the meter traps.
                taken++;
                meter.units(o.cost);
                throw new IllegalStateException("the budget should have run out");
            }
        }
        // The arguments as they are now: a plain parameter is a read-only value, so the call leaves them as they are.
        Object[] args = Arrays.copyOf(slots, n);
        long before = meter.spent();
        Object result;
        try {
            result = in.invokeIn(f, slots, site);
        } catch (Trap t) {
            if (t.code == Code.R0011) keep(f, args, new Outcome(null, meter.spent() - before, room));
            throw t;
        }
        long cost = meter.spent() - before;
        if (cost >= MIN_COST) keep(f, args, new Outcome(Values.copy(result, FREE), cost, room));
        return result;
    }

    private void keep(FnDecl f, Object[] args, Outcome o) {
        if (!hashable(args, args.length)) return;
        Object[] own = new Object[args.length];
        for (int i = 0; i < args.length; i++) own[i] = Values.copy(args[i], FREE);
        calls.computeIfAbsent(f, k -> new HashMap<>()).put(new Key(own), o);
    }

    /** Whether a call of f depends on its arguments alone, which are values: not a host fn's or a closure's. */
    private static boolean keepable(FnDecl f) {
        if (f.host || !f.captures.isEmpty()) return false;
        for (int i = 0, n = f.params.size(); i < n; i++) {
            LocalVar p = f.paramVars.get(i);
            if (p.byRef || p.type instanceof Type.FnT) return false;
        }
        return true;
    }

    private static boolean hashable(Object[] vs, int n) {
        for (int i = 0; i < n; i++) if (!hashable(vs[i])) return false;
        return true;
    }

    private static boolean hashable(Object v) {
        return switch (v) {
            case Long _, Double _, Boolean _, StrV _ -> true;
            case ListV l -> hashable(l.items, l.len);
            case ArrV a -> hashable(a.items, a.items.length);
            case DequeV d -> {
                for (int i = 0; i < d.len; i++) if (!hashable(d.get(i))) yield false;
                yield true;
            }
            case StructV s -> hashable(s.fields, s.fields.length);
            case EnumV e -> hashable(e.payload, e.payload.length);
            case MapV m -> hashable(m.keys, m.len) && hashable(m.vals, m.len);
            case null, default -> false;
        };
    }

    /** A hash of the first n values, consistent with {@link #sameAll}. */
    private static int hashAll(Object[] vs, int n) {
        int h = n;
        for (int i = 0; i < n; i++) h = 31 * h + hash(vs[i]);
        return h;
    }

    private static int hash(Object v) {
        return switch (v) {
            case StrV s -> 31 * s.cap + Arrays.hashCode(Arrays.copyOf(s.b, s.len));
            case ListV l -> 31 * l.items.length + hashAll(l.items, l.len);
            case ArrV a -> hashAll(a.items, a.items.length);
            case DequeV d -> 31 * d.items.length + hashAll(d.asList().items, d.len);
            case StructV s -> hashAll(s.fields, s.fields.length);
            case EnumV e -> 31 * e.tag + hashAll(e.payload, e.payload.length);
            case MapV m -> 31 * (31 * m.keys.length + hashAll(m.keys, m.len)) + hashAll(m.vals, m.len);
            case Double d -> Long.hashCode(Double.doubleToRawLongBits(d));
            default -> v.hashCode();
        };
    }

    private static boolean sameAll(Object[] x, Object[] y, int n) {
        for (int i = 0; i < n; i++) if (!same(x[i], y[i])) return false;
        return true;
    }

    /** Whether two values are the same: of the same capacity, with the same elements, bit for bit. */
    private static boolean same(Object a, Object b) {
        return switch (a) {
            case StrV x when b instanceof StrV y -> x.cap == y.cap && Arrays.equals(x.b, 0, x.len, y.b, 0, y.len);
            case ListV x when b instanceof ListV y -> x.items.length == y.items.length && x.len == y.len
                && sameAll(x.items, y.items, x.len);
            case ArrV x when b instanceof ArrV y -> x.items.length == y.items.length && sameAll(x.items, y.items, x.items.length);
            case DequeV x when b instanceof DequeV y -> x.items.length == y.items.length && x.len == y.len
                && sameAll(x.asList().items, y.asList().items, x.len);
            case StructV x when b instanceof StructV y -> x.fields.length == y.fields.length
                && sameAll(x.fields, y.fields, x.fields.length);
            case EnumV x when b instanceof EnumV y -> x.tag == y.tag && x.payload.length == y.payload.length
                && sameAll(x.payload, y.payload, x.payload.length);
            case MapV x when b instanceof MapV y -> x.keys.length == y.keys.length && x.len == y.len
                && sameAll(x.keys, y.keys, x.len) && sameAll(x.vals, y.vals, x.len);
            // A float is the same only with the same bits: -0.0 is not 0.0, and each nan is its own.
            case Double x when b instanceof Double y -> Double.doubleToRawLongBits(x) == Double.doubleToRawLongBits(y);
            case StrV _, ListV _, ArrV _, DequeV _, StructV _, EnumV _, MapV _, Double _ -> false;
            default -> a.equals(b);
        };
    }
}
