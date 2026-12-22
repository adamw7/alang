package alang.check;

import alang.ast.Ast.*;
import alang.ast.Builtin;
import alang.diag.Span;
import alang.types.PrimKind;
import alang.types.Type;
import alang.util.Json;
import java.math.BigInteger;
import java.util.*;
import java.util.function.Function;

import static alang.check.BuiltinCosts.E;
import static alang.check.BuiltinCosts.INF;
import static alang.check.BuiltinCosts.S;
import static alang.check.BuiltinCosts.add;
import static alang.check.BuiltinCosts.bits;
import static alang.check.BuiltinCosts.mul;
import static alang.check.BuiltinCosts.narrowInt;
import static alang.check.BuiltinCosts.weight;

/**
 * The static step bound of a program: for each function and test, the most steps a call of it can cost, whatever
 * its arguments, before it is made. ALang has no recursion, every `while` has a limit and every value a capacity,
 * so the steps the interpreter counts ({@code alang.interp.Meter}) are finite; this finds a bound on them by walking
 * each routine once:
 * <ul>
 * <li>a statement is a step, and a loop runs its body at most as many times as its limit, its range or the
 *     capacity of what it goes through allow;</li>
 * <li>an integer's range is followed through constants, `let`s, `len`, `min` and arithmetic, and narrowed by the
 *     `requires` clauses of a function and the arguments of each call of it: `requires n <= 100` bounds
 *     `for i in 0..n`;</li>
 * <li>the work on data is bounded by the capacities of the types ({@link BuiltinCosts}).</li>
 * </ul>
 * A loop over a range that nothing bounds (an i64 parameter without a `requires`, a `var` changed in a loop) has
 * no bound, and neither has a routine that runs it: {@link Entry#why} says where and why. Every bound is an upper
 * bound, often several times the real cost, as it assumes every loop runs to its limit and every builtin does all
 * the work its types allow; it holds for every run, those that trap included, provided a host fn's replies are no
 * longer than the JSON of their types.
 */
public final class StepBound {
    /** Why a routine has no bound: the loop (or call) that has none, and the functions through which it is reached. */
    public record Why(Span span, String text, List<String> through) {}

    /** A routine and its bound, in units (INF for none), with why it has none. */
    public record Entry(String label, Routine routine, long units, Why why) {
        public boolean bounded() {
            return units < INF;
        }

        /** The most steps a call can report: the units of its work, whole steps of it. */
        public long maxSteps() {
            return bounded() ? units / S : -1;
        }
    }

    /** An interval of integers; Long.MIN_VALUE and Long.MAX_VALUE stand for no bound below and above. */
    record Ival(long lo, long hi) {
        static final long NEG = Long.MIN_VALUE;
        static final long POS = Long.MAX_VALUE;
        /** Beyond this, a bound is no bound: what is computed from it could overflow a long. */
        static final long FAR = 1L << 62;
        static final Ival ANY = new Ival(NEG, POS);

        static Ival of(long lo, long hi) {
            return new Ival(lo <= -FAR ? NEG : lo, hi >= FAR ? POS : hi);
        }

        static Ival of(BigInteger lo, BigInteger hi) {
            return of(clamp(lo), clamp(hi));
        }

        static Ival point(long v) {
            return of(v, v);
        }

        static long clamp(BigInteger v) {
            if (v.compareTo(BigInteger.valueOf(FAR)) >= 0) return POS;
            if (v.compareTo(BigInteger.valueOf(-FAR)) <= 0) return NEG;
            return v.longValue();
        }

        BigInteger bigLo() {
            return lo == NEG ? null : BigInteger.valueOf(lo);
        }

        BigInteger bigHi() {
            return hi == POS ? null : BigInteger.valueOf(hi);
        }

        Ival meet(Ival o) {
            return new Ival(Math.max(lo, o.lo), Math.min(hi, o.hi));
        }

        Ival join(Ival o) {
            return new Ival(Math.min(lo, o.lo), Math.max(hi, o.hi));
        }

        boolean empty() {
            return lo > hi;
        }
    }

    public final List<Entry> routines = new ArrayList<>();
    /** Entry points: main, tools and tests. */
    public final List<Entry> roots = new ArrayList<>();

    private final Program program;
    private final Function<Expr, String> text;
    /** For each host fn, the functions tests bind it to: a call of it in a test runs one of them. */
    private final Map<FnDecl, List<FnDecl>> bindings = new HashMap<>();
    private final Map<Context, Cost> costs = new HashMap<>();
    private final Map<FnDecl, Integer> contexts = new HashMap<>();
    private final Map<Type.FnT, Cost> dynamic = new HashMap<>();

    /** How many argument ranges a function is costed for before the rest share its cost for any arguments. */
    private static final int MAX_CONTEXTS = 16;

    private record Cost(long units, Why why) {}

    /** A function and the ranges of its integer arguments (null for any other, or for any value). */
    private record Context(FnDecl fn, List<Ival> args) {}

    private StepBound(Program program, Function<Expr, String> text) {
        this.program = program;
        this.text = text;
    }

    /**
     * Bounds every routine of a program without errors and without recursion, and records each bound on its routine
     * ({@link Routine#maxUnits}) and each builtin call's on the call ({@link Call#maxUnits}), which the interpreter
     * checks its runs against when the tests audit it.
     */
    static StepBound compute(Program program, Function<Expr, String> text) {
        StepBound b = new StepBound(program, text);
        for (TestDecl t : program.itemsOf(TestDecl.class)) {
            t.hosts.forEach((host, impl) -> b.bindings.computeIfAbsent(host, k -> new ArrayList<>()).add(impl));
        }
        for (FnDecl f : program.itemsOf(FnDecl.class)) {
            if (f.generic()) {
                for (FnDecl inst : f.instances.values()) b.routines.add(b.entry("fn " + Checker.instanceLabel(inst), inst));
                continue;
            }
            if (f.iface != null) continue;
            Entry e = b.entry("fn " + f.name, f);
            b.routines.add(e);
            if (f.tool || f.name.equals("main")) b.roots.add(e);
        }
        for (TestDecl t : program.itemsOf(TestDecl.class)) {
            Entry e = b.entry("test \"" + t.name + "\"", t);
            b.routines.add(e);
            b.roots.add(e);
        }
        return b;
    }

    /** The entry of routine r, for any arguments: its calls of others are costed for the arguments they pass. */
    private Entry entry(String label, Routine r) {
        Cost c;
        if (r instanceof FnDecl f && f.host) {
            c = hostCost(f);
        } else {
            Walk w = new Walk(true);
            long units = w.routine(r, null);
            c = new Cost(units, units < INF ? null : w.why != null ? w.why : tooLarge(r.span));
        }
        r.maxUnits = c.units;
        return new Entry(label, r, c.units, c.why);
    }

    private static Why tooLarge(Span at) {
        return new Why(at, "its worst case is more steps than can be counted", List.of());
    }

    /** The entry of routine r, or null for one not bounded here (a function of an interface). */
    public Entry of(Routine r) {
        for (Entry e : routines) if (e.routine == r) return e;
        return null;
    }

    /** The largest bound of an entry point, or -1 when one has none. */
    public long maxSteps() {
        long m = 0;
        for (Entry e : roots) {
            if (!e.bounded()) return -1;
            m = Math.max(m, e.maxSteps());
        }
        return m;
    }

    /** Why, in words: "the for loop at line 7 runs up to `n` times, and nothing bounds `n` (through `split`)". */
    public String explain(Why why) {
        Span at = why.span;
        String where = (at.file() == null || at.file() == program.source ? "" : at.file().path + " ") + "line " + at.line();
        String s = why.text.replace("{at}", where);
        if (!why.through.isEmpty()) s += " (through `" + String.join("` and `", why.through) + "`)";
        return s;
    }

    public Map<String, Object> toJson() {
        List<Object> list = new ArrayList<>();
        for (Entry e : routines) {
            Map<String, Object> j = Json.obj("name", e.label, "max_steps", e.bounded() ? e.maxSteps() : null,
                "entry_point", roots.contains(e));
            if (!e.bounded()) j.put("unbounded", explain(e.why));
            list.add(j);
        }
        long max = maxSteps();
        return Json.obj("max_steps", max < 0 ? null : max, "routines", list);
    }

    // ------------------------------------------------------------------ calls

    /** What a call of function f costs when its integer arguments are in {@code args} (null: in any range). */
    private Cost fnCost(FnDecl f, List<Ival> args) {
        if (f.host) return hostCost(f);
        if (f.iface != null) return new Cost(0, null);
        int known = contexts.getOrDefault(f, 0);
        Context key = new Context(f, args);
        Cost c = costs.get(key);
        if (c != null) return c;
        if (args != null && known >= MAX_CONTEXTS) return fnCost(f, null);
        Walk w = new Walk(false);
        long units = w.routine(f, args);
        c = new Cost(units, units < INF ? null : w.why != null ? w.why : tooLarge(f.span));
        costs.put(key, c);
        contexts.put(f, known + 1);
        return c;
    }

    /**
     * What a call of host fn f costs: a step, its arguments written as JSON, its reply read as text and as a value
     * (a reply no longer than its type's longest JSON); in a test that binds it, what the function it is bound to
     * costs, whichever is more.
     */
    private Cost hostCost(FnDecl f) {
        Cost known = costs.get(new Context(f, null));
        if (known != null) return known;
        long units = S;
        for (LocalVar p : f.paramVars) units = add(units, BuiltinCosts.json(p.type));
        units = add(units, BuiltinCosts.jsonLength(f.ret), mul(2, weight(f.ret)));
        Walk w = new Walk(false);
        for (Expr r : f.requires) units = add(units, w.expr(r));
        Why why = null;
        for (FnDecl impl : bindings.getOrDefault(f, List.of())) {
            Cost c = fnCost(impl, null);
            long total = add(c.units, paramCopies(impl), mul(2, weight(f.ret)));
            if (total > units) units = total;
            if (c.why != null && why == null) why = through(c.why, impl.name);
        }
        Cost c = new Cost(units, units < INF ? null : why != null ? why : tooLarge(f.span));
        costs.put(new Context(f, null), c);
        return c;
    }

    /** What passing values to the parameters of f costs: each coerced to its parameter's type. */
    private static long paramCopies(FnDecl f) {
        long units = 0;
        for (LocalVar p : f.paramVars) if (!p.byRef) units = add(units, mul(2, weight(p.type)));
        return units;
    }

    /** What a call of a function value of type ft costs: the costliest function of that type the program uses as one. */
    private Cost dynamicCost(Type.FnT ft) {
        Cost known = dynamic.get(ft);
        if (known != null) return known;
        long units = 0;
        Why why = null;
        for (FnDecl v : program.functionValues) {
            if (!v.fnType().equals(ft) || v.generic()) continue;
            Cost c = fnCost(v, null);
            long total = add(c.units, paramCopies(v));
            if (total > units) units = total;
            if (c.why != null && why == null) why = through(c.why, v.name);
        }
        Cost c = new Cost(units, units < INF ? null : why);
        dynamic.put(ft, c);
        return c;
    }

    /** The capacity of a str, list, set, deque or map type, the length of an array type; -1 for any other type. */
    static long capacityOf(Type t) {
        if (t instanceof Type.ArrayT a) return a.len();
        if (t instanceof Type.Str || t instanceof Type.ListT || t instanceof Type.SetT || t instanceof Type.DequeT
            || t instanceof Type.MapT) {
            return Type.capacity(t);
        }
        return -1;
    }

    /**
     * The source text of e, as a reader would write it on its own: an operand written in parentheses, such as the
     * `(n + 1) / 2` of `0..(n + 1) / 2`, has its span start inside them, so a parenthesis it lacks is added back.
     */
    private String shown(Expr e) {
        String t = text.apply(e);
        int depth = 0;
        int missing = 0;
        for (int i = 0; i < t.length(); i++) {
            if (t.charAt(i) == '(') depth++;
            if (t.charAt(i) == ')' && --depth < 0) {
                missing++;
                depth = 0;
            }
        }
        return "(".repeat(missing) + t + ")".repeat(depth);
    }

    private static Why through(Why why, String fn) {
        List<String> chain = new ArrayList<>();
        chain.add(fn);
        chain.addAll(why.through);
        return new Why(why.span, why.text, chain);
    }

    // ------------------------------------------------------------------ the walk

    /**
     * One walk over a routine, with what it knows of the ranges of its integer variables: a variable no `let` gives
     * a value it keeps has the range of its type. Names are unique in a routine and never shadowed, so one map serves.
     */
    private final class Walk {
        /** Whether this is the walk that records the bounds of the routine's builtin calls (one for any arguments). */
        final boolean record;
        final Map<LocalVar, Ival> values = new HashMap<>();
        /** For a collection or str variable, the most elements it holds when `requires len(xs) <= n` says so. */
        final Map<LocalVar, Long> lengths = new HashMap<>();
        Why why;

        Walk(boolean record) {
            this.record = record;
        }

        long routine(Routine r, List<Ival> args) {
            long units = 0;
            if (r instanceof FnDecl f) {
                for (int i = 0; i < f.paramVars.size(); i++) {
                    LocalVar p = f.paramVars.get(i);
                    if (args != null && i < args.size() && args.get(i) != null && narrowInt(p.type) && !p.byRef) {
                        values.put(p, args.get(i).meet(range(p.type)));
                    }
                }
                for (int round = 0; round < 2; round++) for (Expr req : f.requires) refine(req);
                for (Expr req : f.requires) units = add(units, expr(req));
                units = add(units, block(f.body));
                for (Expr ens : f.ensures) units = add(units, expr(ens));
                return add(units, mul(2, weight(f.ret)));
            }
            return block(r.body);
        }

        void unbounded(Span at, String what) {
            if (why == null) why = new Why(at, what, List.of());
        }

        void fromCall(Cost c, String fn) {
            if (c.units >= INF && why == null && c.why != null) why = through(c.why, fn);
        }

        // -------------------------------------------------------------- statements

        long block(Block b) {
            long units = 0;
            if (b == null) return 0;
            for (Stmt s : b.array()) units = add(units, stmt(s));
            return units;
        }

        long stmt(Stmt s) {
            long units = S;
            return switch (s) {
                case Let l -> {
                    if (!l.mutable && narrowInt(l.var.type)) values.put(l.var, ival(l.init));
                    yield add(units, expr(l.init), mul(2, weight(l.var.type)));
                }
                case Destructure d -> add(units, expr(d.init), mul(3, weight(d.init.type)), block(d.elseBlock));
                case Assign a -> add(units, add(expr(a.value), target(a.target)), mul(3, weight(a.target.type)));
                case If i -> {
                    long most = block(i.elseBlock);
                    for (int k = 0; k < i.conds.size(); k++) {
                        units = add(units, expr(i.conds.get(k)));
                        most = Math.max(most, block(i.blocks.get(k)));
                    }
                    yield add(units, most);
                }
                case ExprStmt x -> add(units, expr(x.expr));
                case Return r -> r.value == null ? units : add(units, expr(r.value), mul(2, weight(r.value.type)));
                case Break b -> b.value == null ? units : add(units, expr(b.value), mul(2, weight(b.value.type)));
                case Continue c -> units;
                case Match m -> {
                    units = add(units, expr(m.subject));
                    long most = 0;
                    for (Arm a : m.arms) {
                        units = add(units, weight(m.subject.type), expr(a.guard()));
                        most = Math.max(most, block(a.body()));
                    }
                    yield add(units, most);
                }
                case Assert a -> add(units, expr(a.cond));
                case While w -> add(units, whileLoop(w));
                case For f -> add(units, forLoop(f));
            };
        }

        /** The work of assigning to the place e beyond evaluating it: adding a key to a map. */
        long target(Expr e) {
            long units = expr(e);
            if (e instanceof Index ix && ix.target.type instanceof Type.MapT mt) {
                units = add(units, mul(2, mt.cap()), mul(3, weight(mt.key())));
            }
            return units;
        }

        long whileLoop(While w) {
            long units = expr(w.limit);
            Ival limit = ival(w.limit);
            long n;
            if (limit.hi == Ival.POS) {
                unbounded(w.span, "the while loop at {at} runs up to `" + shown(w.limit) + "` times, and nothing bounds "
                    + "that: give the loop a smaller limit, or bound it with a `requires` clause");
                n = INF;
            } else {
                n = Math.max(0, limit.hi);
            }
            long test = add(expr(w.cond), expr(w.guard), w.pattern == null ? 0 : weight(w.cond.type));
            long body = add(S, block(w.body));
            return add(units, mul(add(n, 1), test), mul(n, body));
        }

        long forLoop(For f) {
            long units;
            long n;
            if (f.isRange()) {
                units = add(expr(f.from), expr(f.to), expr(f.step));
                Ival from = ival(f.from);
                Ival to = ival(f.to);
                long step = 1;
                if (f.step != null) step = Math.max(1, ival(f.step).lo);
                if (from.lo == Ival.NEG || to.hi == Ival.POS) {
                    Expr open = to.hi == Ival.POS ? f.to : f.from;
                    unbounded(f.span, "the for loop at {at} runs up to `" + shown(open) + "`, and nothing bounds that: "
                        + "bound it with a `requires` clause, or with min()");
                    n = INF;
                } else {
                    BigInteger span = BigInteger.valueOf(to.hi).subtract(BigInteger.valueOf(from.lo));
                    if (f.inclusive) span = span.add(BigInteger.ONE);
                    BigInteger count = span.signum() <= 0 ? BigInteger.ZERO
                        : span.add(BigInteger.valueOf(step - 1)).divide(BigInteger.valueOf(step));
                    n = count.bitLength() >= 62 ? INF : count.longValue();
                    if (n >= INF) unbounded(f.span, "the for loop at {at} runs more times than can be counted");
                }
                if (narrowInt(f.var.type)) {
                    long hi = to.hi == Ival.POS || f.inclusive ? to.hi : to.hi - 1;
                    values.put(f.var, Ival.of(from.lo, hi).meet(range(f.var.type)));
                }
            } else {
                Call pieces = f.pieces();
                Expr source = f.source();
                units = expr(source);
                long cap = length(source);
                if (pieces == null) {
                    n = cap;
                    // The copy of a collection the body may change, made before the first iteration.
                    if (f.snapshot) units = add(units, weight(source.type));
                } else {
                    for (int i = 1; i < pieces.args.size(); i++) units = add(units, expr(pieces.args.get(i).expr()));
                    Builtin b = pieces.builtin;
                    n = b == Builtin.CHARS ? cap : add(cap, 1);
                    long sep = pieces.args.size() > 1 ? BuiltinCosts.capacity(pieces.args.get(1).expr().type) : 0;
                    // The search for each separator, the piece copied into the loop variable and the text copied once.
                    long each = b == Builtin.WINDOWS || b == Builtin.CHUNKS ? add(E, weight(source.type)) : add(2 * E, cap);
                    units = add(units, mul(2, weight(source.type)), mul(2, add(cap, 1), add(E + 1, sep)));
                    units = add(units, mul(n, each));
                }
                if (f.indexVar != null && narrowInt(f.indexVar.type)) values.put(f.indexVar, Ival.of(0, Math.max(0, n - 1)));
            }
            return add(units, mul(n, add(S, block(f.body))));
        }

        // -------------------------------------------------------------- expressions

        long expr(Expr e) {
            if (e == null) return 0;
            return switch (e) {
                case Name n -> 0;
                case IntLit i -> 0;
                case FloatLit f -> 0;
                case BoolLit b -> 0;
                case StrLit s -> s.value.length;
                case FieldAccess f -> f.constant != null || f.function != null || f.variant != null ? 0 : expr(f.target);
                case Index ix -> {
                    long units = add(expr(ix.target), expr(ix.index));
                    if (ix.target.type instanceof Type.MapT mt) units = add(units, lookup(mt.cap(), mt.key()));
                    yield units;
                }
                case SliceExpr s -> add(add(expr(s.target), expr(s.from), expr(s.to)), mul(2, weight(s.type)), E);
                case Call c -> call(c);
                case VariantCall v -> {
                    if (v.asCall != null) yield expr(v.asCall);
                    if (v.asValueCall != null) yield expr(v.asValueCall);
                    yield args(v.args);
                }
                case CallValue cv -> {
                    long units = add(expr(cv.callee), args(cv.args));
                    Cost c = dynamicCost((Type.FnT) cv.callee.type);
                    fromCall(c, shown(cv.callee));
                    yield add(units, c.units);
                }
                case StructLit s -> {
                    long units = 0;
                    for (FieldInit f : s.fields) units = add(units, expr(f.value()), mul(2, weight(f.value().type)));
                    if (s.base != null) units = add(units, expr(s.base), mul(2, weight(s.type)));
                    yield units;
                }
                case Convert c -> add(expr(c.arg), mul(2, add(weight(c.arg.type), weight(c.type))));
                case Resize r -> {
                    long units = add(expr(r.arg), mul(2, add(weight(r.arg.type), weight(r.type))));
                    if (r.arg.type instanceof Type.Prim) units = add(units, BuiltinCosts.text(r.arg.type));
                    yield units;
                }
                case Unary u -> expr(u.operand);
                case Binary b -> {
                    long units = add(expr(b.left), expr(b.right));
                    if ((b.op.isEquality() || b.op.isOrdering()) && !(b.left.type instanceof Type.Prim)) {
                        units = add(units, mul(2, weight(b.left.type)));
                    }
                    yield units;
                }
                case Try t -> add(expr(t.inner), weight(t.inner.type));
                case TupleLit t -> {
                    long units = 0;
                    for (Expr x : t.elems) units = add(units, expr(x), mul(2, weight(x.type)));
                    yield units;
                }
                case ArrayLit a -> {
                    long units = add(mul(2, weight(a.type)), E);
                    for (Expr x : a.elems) units = add(units, expr(x), mul(2, weight(x.type)));
                    if (a.type instanceof Type.MapT || a.type instanceof Type.SetT) {
                        // Each entry is put in its place in order, moving the ones after it.
                        Type key = a.type instanceof Type.MapT mt ? mt.key() : Type.elems(a.type).get(0);
                        long cap = Type.capacity(a.type);
                        units = add(units, mul(a.elems.size(), add(lookup(cap, key), mul(2, cap))));
                    }
                    yield units;
                }
                case Repeat r -> add(add(expr(r.value), expr(r.count)), mul(2, weight(r.type)), mul(2, weight(r.value.type)));
                case IfExpr i -> add(expr(i.cond), Math.max(expr(i.then), expr(i.otherwise)), mul(2, weight(i.type)));
                case MatchExpr m -> {
                    long units = expr(m.subject);
                    long most = 0;
                    for (ExprArm a : m.arms) {
                        units = add(units, weight(m.subject.type), expr(a.guard()));
                        most = Math.max(most, expr(a.value()));
                    }
                    yield add(units, most, mul(2, weight(m.type)));
                }
                case LoopExpr l -> {
                    long units = l.loop instanceof While w ? whileLoop(w) : forLoop((For) l.loop);
                    yield add(units, expr(l.otherwise), mul(3, weight(l.type)));
                }
                case Lambda l -> captures(l.fn);
            };
        }

        /** The arguments of a call or literal, evaluated and each coerced to where it goes. */
        long args(List<Arg> args) {
            long units = 0;
            if (args == null) return 0;
            for (Arg a : args) units = add(units, expr(a.expr()), mul(2, weight(a.expr().type)));
            return units;
        }

        /** A binary search among {@code cap} keys of type {@code key}. */
        long lookup(long cap, Type key) {
            return mul(bits(cap) + 1, add(2 * E, weight(key)));
        }

        /** The copies a closure makes of the variables it reads, each time it is evaluated. */
        long captures(FnDecl closure) {
            long units = 0;
            for (LocalVar outer : closure.captures.values()) units = add(units, E, weight(outer.type));
            return units;
        }

        long call(Call c) {
            if (c.asExpr != null) return expr(c.asExpr);
            long units = 0;
            for (Arg a : c.args) units = add(units, expr(a.expr()));
            if (c.builtin != null) {
                long[] highest = new long[c.args.size()];
                for (int i = 0; i < highest.length; i++) highest[i] = ival(c.args.get(i).expr()).hi;
                units = add(units, BuiltinCosts.own(c, highest));
                long n = BuiltinCosts.callbacks(c);
                if (n > 0) {
                    Cost each;
                    if (c.fnArg != null) {
                        Cost f = fnCost(c.fnArg, null);
                        each = new Cost(add(f.units, paramCopies(c.fnArg)), f.why);
                        fromCall(f, c.fnArg.name);
                    } else {
                        each = dynamicCost((Type.FnT) c.fnArgLocal.type);
                        fromCall(each, c.fnArgLocal.name);
                    }
                    units = add(units, mul(n, add(E, each.units)));
                }
                if (record) c.maxUnits = units;
                return units;
            }
            if (c.fn != null) {
                List<Ival> args = new ArrayList<>();
                for (int i = 0; i < c.fn.paramVars.size(); i++) {
                    LocalVar p = c.fn.paramVars.get(i);
                    if (!p.byRef) units = add(units, mul(2, weight(p.type)));
                    args.add(i < c.args.size() && narrowInt(p.type) && !p.byRef ? ival(c.args.get(i).expr()) : null);
                }
                Cost f = fnCost(c.fn, args);
                fromCall(f, c.fn.name);
                return add(units, f.units);
            }
            if (c.fnParam != null && c.fnParam.type instanceof Type.FnT ft) {
                for (Arg a : c.args) units = add(units, mul(2, weight(a.expr().type)));
                Cost f = dynamicCost(ft);
                fromCall(f, c.fnParam.name);
                return add(units, f.units);
            }
            return units;
        }

        /** The most elements (bytes of a str) the value of e can hold: its capacity, or less if a `requires` says so. */
        long length(Expr e) {
            long cap = Math.max(0, capacityOf(e.type));
            if (e instanceof Name n && n.local != null && lengths.containsKey(n.local)) cap = Math.min(cap, lengths.get(n.local));
            return cap;
        }

        // -------------------------------------------------------------- integer ranges

        /** The range of an integer type whose values fit a long; any other type has no range here. */
        Ival range(Type t) {
            if (!narrowInt(t)) return Ival.ANY;
            PrimKind k = Type.kind(t);
            return Ival.of(k.min(), k.max());
        }

        /** The values the integer expression e can have: a range that holds each of them. */
        Ival ival(Expr e) {
            if (e == null || !narrowInt(e.type)) return Ival.ANY;
            Ival r = range(e.type);
            Ival v = switch (e) {
                case IntLit i -> i.value.bitLength() < 63 ? Ival.point(i.value.longValue()) : Ival.ANY;
                case Name n -> {
                    if (n.capacity != null) yield Ival.point(n.capacity);
                    if (n.local != null) yield values.getOrDefault(n.local, Ival.ANY);
                    yield n.constant != null && n.constant.value instanceof Long x ? Ival.point(x) : Ival.ANY;
                }
                case FieldAccess f -> f.constant != null && f.constant.value instanceof Long x ? Ival.point(x) : Ival.ANY;
                case Call c -> callIval(c);
                case Binary b -> binary(b);
                case Unary u when u.op == UnOp.NEG -> {
                    Ival x = ival(u.operand);
                    yield new Ival(x.hi == Ival.POS ? Ival.NEG : -x.hi, x.lo == Ival.NEG ? Ival.POS : -x.lo);
                }
                case Convert c -> narrowInt(c.arg.type) ? ival(c.arg) : Ival.ANY;
                case IfExpr i -> ival(i.then).join(ival(i.otherwise));
                default -> Ival.ANY;
            };
            Ival out = v.meet(r);
            return out.empty() ? r : out;
        }

        Ival callIval(Call c) {
            if (c.asExpr != null) return ival(c.asExpr);
            if (c.builtin == null) return Ival.ANY;
            List<Expr> a = c.args.stream().map(Arg::expr).toList();
            return switch (c.builtin) {
                case LEN, CHAR_COUNT -> a.size() == 1 ? Ival.of(0, length(a.get(0))) : Ival.ANY;
                case CAP -> a.size() == 1 && capacityOf(a.get(0).type) >= 0 ? Ival.point(capacityOf(a.get(0).type)) : Ival.ANY;
                case MIN, MAX -> {
                    if (a.size() != 2) yield Ival.ANY;
                    Ival x = ival(a.get(0));
                    Ival y = ival(a.get(1));
                    yield c.builtin == Builtin.MIN ? new Ival(Math.min(x.lo, y.lo), Math.min(x.hi, y.hi))
                        : new Ival(Math.max(x.lo, y.lo), Math.max(x.hi, y.hi));
                }
                case CLAMP -> a.size() == 3 ? new Ival(ival(a.get(1)).lo, ival(a.get(2)).hi) : Ival.ANY;
                case ABS -> {
                    Ival x = ival(a.get(0));
                    if (x.lo == Ival.NEG || x.hi == Ival.POS) yield Ival.of(0, Ival.POS);
                    yield Ival.of(x.lo >= 0 ? x.lo : x.hi <= 0 ? -x.hi : 0, Math.max(Math.abs(x.lo), Math.abs(x.hi)));
                }
                case COUNT, COUNT_IF -> Ival.of(0, length(a.get(0)));
                default -> Ival.ANY;
            };
        }

        Ival binary(Binary b) {
            Ival x = ival(b.left);
            Ival y = ival(b.right);
            BigInteger xl = x.bigLo();
            BigInteger xh = x.bigHi();
            BigInteger yl = y.bigLo();
            BigInteger yh = y.bigHi();
            return switch (b.op) {
                case ADD -> Ival.of(xl == null || yl == null ? Ival.NEG : Ival.clamp(xl.add(yl)),
                    xh == null || yh == null ? Ival.POS : Ival.clamp(xh.add(yh)));
                case SUB -> Ival.of(xl == null || yh == null ? Ival.NEG : Ival.clamp(xl.subtract(yh)),
                    xh == null || yl == null ? Ival.POS : Ival.clamp(xh.subtract(yl)));
                case MUL -> {
                    if (xl == null || xh == null || yl == null || yh == null) yield Ival.ANY;
                    BigInteger[] p = {xl.multiply(yl), xl.multiply(yh), xh.multiply(yl), xh.multiply(yh)};
                    BigInteger lo = p[0];
                    BigInteger hi = p[0];
                    for (BigInteger v : p) {
                        lo = lo.min(v);
                        hi = hi.max(v);
                    }
                    yield Ival.of(lo, hi);
                }
                // Integer division by a positive divisor moves a value toward 0, never away from it.
                case DIV -> y.lo >= 1 ? new Ival(Math.min(0, x.lo), Math.max(0, x.hi)) : Ival.ANY;
                case MOD -> {
                    // The remainder has the sign of the dividend and is smaller than the divisor.
                    long m = y.lo == Ival.NEG || y.hi == Ival.POS ? Ival.POS : Math.max(Math.abs(y.lo), Math.abs(y.hi)) - 1;
                    if (x.lo >= 0) yield Ival.of(0, Math.min(x.hi, m));
                    if (m == Ival.POS) yield Ival.ANY;
                    yield Ival.of(-m, m);
                }
                default -> Ival.ANY;
            };
        }

        /** Narrows the ranges of the parameters a `requires` clause compares with something whose range is known. */
        void refine(Expr clause) {
            if (!(clause instanceof Binary b)) return;
            if (b.op == BinOp.AND) {
                refine(b.left);
                refine(b.right);
                return;
            }
            if (!b.op.isOrdering() && b.op != BinOp.EQ) return;
            narrow(b.left, b.op, ival(b.right));
            narrow(b.right, flip(b.op), ival(b.left));
        }

        private BinOp flip(BinOp op) {
            return switch (op) {
                case LT -> BinOp.GT;
                case LE -> BinOp.GE;
                case GT -> BinOp.LT;
                case GE -> BinOp.LE;
                default -> op;
            };
        }

        /** Narrows what {@code e} can be, given {@code e op other}: e a variable that keeps its value, or its len. */
        private void narrow(Expr e, BinOp op, Ival other) {
            long lo = Ival.NEG;
            long hi = Ival.POS;
            switch (op) {
                case LT -> hi = other.hi == Ival.POS ? Ival.POS : other.hi - 1;
                case LE -> hi = other.hi;
                case GT -> lo = other.lo == Ival.NEG ? Ival.NEG : other.lo + 1;
                case GE -> lo = other.lo;
                default -> {
                    lo = other.lo;
                    hi = other.hi;
                }
            }
            if (e instanceof Call c && c.builtin == Builtin.LEN && c.args.size() == 1 && c.args.get(0).expr() instanceof Name n
                && n.local != null && hi != Ival.POS) {
                // A `mut` parameter may grow after the call.
                if (n.local.mutable || n.local.byRef) return;
                lengths.merge(n.local, Math.max(0, hi), Math::min);
                return;
            }
            if (e instanceof Name n && n.local != null && !n.local.mutable && !n.local.byRef && narrowInt(n.local.type)) {
                Ival now = values.getOrDefault(n.local, range(n.local.type)).meet(new Ival(lo, hi));
                if (!now.empty()) values.put(n.local, now);
            }
        }
    }
}
