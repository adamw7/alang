package alang.check;

import alang.ast.Ast.*;
import alang.ast.Builtin;
import alang.diag.*;
import alang.interp.Interpreter;
import alang.interp.KnownCalls;
import alang.interp.Meter;
import alang.interp.Trap;
import alang.interp.Values;
import alang.types.PrimKind;
import alang.types.Type;
import java.math.BigInteger;
import java.util.*;
import java.util.function.Function;

/**
 * E0901: an operation that traps every time it runs, found before the run (SPEC §11.1). ALang is deterministic, so what
 * is computed only from literals, constants, variables set from them and calls of the program's functions with such
 * arguments has the same value on every run: the checker evaluates it, as the interpreter would, within a budget of
 * steps, and a trap there is one every run that reaches it meets. A statement all of whose variables are known runs
 * whole (loops, branches and matches too) and leaves what it changes known; others are looked at part by part, and
 * forget what they may change. A trap inside a function is reported at the call that leads to it, unless it is
 * reported where it is, as one every call meets.
 *
 * <p>Some operations trap whatever their other operands are: a division by a known 0, a shift by a known amount past
 * the width, a known index past the length of an array or the capacity of a list or str, a builtin given a known
 * argument outside its domain, a call whose known arguments fail the callee's `requires`, a `while` whose condition is
 * always true and that nothing leaves. Each is reported where it is written, also in a branch only some inputs reach,
 * but not in one that a known condition rules out (`if false`, `false and x`), nor after a return the known values
 * reach.
 *
 * <p>Not reported: what depends on the input, the host or the run's budget (R0011, R0014 to R0018), `panic`, and, in a
 * test written `traps CODE`, a trap of that code, which the test means.
 */
final class SureTraps {
    /** The most steps one evaluation may take, and all of them together: beyond these a value is not known. */
    static final long STEPS = 100_000;
    static final long TOTAL_STEPS = 10_000_000;
    /** The most bytes a value evaluated here may take, with what building it takes. */
    static final long BYTES = 1 << 20;

    /** Not known: it traps (reported when that is sure), or it is made of what is not known. */
    private static final Object UNKNOWN = new Object();
    /** Known, but too large to evaluate here or past the budget: its parts are looked at one by one. */
    private static final Object SKIPPED = new Object();

    private final Diagnostics diags;
    private final Function<Expr, String> text;
    private final Set<String> reported = new HashSet<>();
    private long left = TOTAL_STEPS;
    /** The costly calls evaluated so far, which the same calls met again take instead of running. */
    private final KnownCalls made = new KnownCalls();

    // The routine being checked: the trap a test means, and the values of the variables known at the statement.
    private Code expected;
    private Object[] slots;
    private final Set<LocalVar> known = new HashSet<>();
    private final Map<Expr, Object> values = new IdentityHashMap<>();

    private SureTraps(Diagnostics diags, Function<Expr, String> text) {
        this.diags = diags;
        this.text = text;
    }

    static void check(Program program, Diagnostics diags, Function<Expr, String> text) {
        SureTraps s = new SureTraps(diags, text);
        for (Item item : program.items) {
            if (item instanceof FnDecl f) {
                if (f.generic()) {
                    for (FnDecl inst : f.instances.values()) s.routine(inst, null);
                } else if (f.iface == null) {
                    s.routine(f, null);
                }
            } else if (item instanceof TestDecl t) {
                s.routine(t, t.expectedTrap);
            }
        }
        s.reportCalls();
    }

    private void routine(Routine r, Code expectedTrap) {
        expected = expectedTrap;
        slots = new Object[r.locals.size()];
        known.clear();
        values.clear();
        if (r instanceof FnDecl f) {
            for (Expr e : f.requires) {
                scan(e);
                if (Boolean.FALSE.equals(values.get(e))) {
                    report(Code.R0006, e.span, "this requires is always false: every call of `" + f.name + "` traps (R0006)",
                        "state what the caller must give, in terms of the parameters, or remove the clause");
                }
            }
            for (Expr e : f.ensures) {
                scan(e);
                if (Boolean.FALSE.equals(values.get(e))) {
                    report(Code.R0007, e.span, "this ensures is always false: every return from `" + f.name + "` traps (R0007)",
                        "state what the function gives, in terms of result and the parameters, or remove the clause");
                }
            }
            if (f.host) return;
        }
        block(r.body);
    }

    // =================================================================== statements

    /**
     * Looks at the statements of b in order; whether b surely leaves before its end (a return, break, continue or `?`
     * that the known values reach), after which nothing in b runs, so nothing more is looked at.
     */
    private boolean block(Block b) {
        if (b == null) return false;
        for (Stmt s : b.stmts()) if (stmt(s)) return true;
        return false;
    }

    /** Looks at s; whether it surely leaves the block it is in. */
    private boolean stmt(Stmt s) {
        // In a test that means another trap, that trap may be what ends the loop.
        if (s instanceof While w && expected == null && neverEnds(w)) {
            report(Code.R0008, w.span, "this while loop always traps (R0008): its condition is always true and nothing in "
                    + "it leaves it (no break, return or ?), so it runs until it passes its limit",
                "give the loop a way out: a condition that becomes false, or a break when its work is done");
        }
        // All it reads is known: it runs as a run would, and what it changes stays known.
        if (!(s instanceof Let || s instanceof Assign || s instanceof ExprStmt || s instanceof Assert) && wholeRunnable(s)) {
            Outcome o = run(s);
            if (o == Outcome.LEFT) return true;
            if (o != Outcome.UNKNOWN) return false;
        }
        switch (s) {
            case Let l -> {
                scan(l.init);
                LocalVar v = l.var;
                if (v == null) return false;
                Object x = value(l.init);
                if (x != null && trackable(v)) {
                    try {
                        slots[v.slot] = Values.coerce(x, v.type, new Meter(0));
                        known.add(v);
                        return false;
                    } catch (Trap t) {
                        // Left unknown: the checker's types make the value fit, so this is no sure trap.
                    }
                }
                known.remove(v);
                // `let top: i64 = pop(mut xs);`: a call that changes its known argument.
                if (!(trackable(v) && mutCall(l.init) && runnable(l.init) && run(s) != Outcome.UNKNOWN)) forget(s);
            }
            case Assign a -> {
                scan(a.value);
                // `m[k] = v` adds k to the map: the place is not read, so only what it is made of is looked at.
                if (a.op == null && a.target instanceof Index ix && ix.target.type instanceof Type.MapT) {
                    scan(ix.target);
                    scan(ix.index);
                } else {
                    scan(a.target);
                }
                if (a.op != null && Type.isInt(a.target.type)) operator(a.op, a.target.type, a.value, a.span);
                LocalVar root = root(a.target);
                if (!(root != null && known.contains(root) && runnable(a.value) && placeKnown(a.target) && run(s) != Outcome.UNKNOWN)) {
                    forget(s);
                }
            }
            case ExprStmt x -> {
                scan(x.expr);
                if (!(mutCall(x.expr) && runnable(x.expr) && run(s) != Outcome.UNKNOWN)) forget(s);
                // `f()?;` that the known values make leave: f() is known to be Option.None or Result.Err.
                return x.expr instanceof Try t && value(t.inner) instanceof Values.EnumV e && !Interpreter.succeeded(t.inner.type, e);
            }
            case If i -> {
                Snapshot before = snapshot();
                Set<LocalVar> changed = new HashSet<>();
                boolean branched = false;
                boolean whole = false;
                for (int k = 0; k < i.conds.size() && !whole; k++) {
                    restore(before);
                    Expr c = i.conds.get(k);
                    scan(c);
                    Object v = values.get(c);
                    if (Boolean.FALSE.equals(v)) continue;
                    if (Boolean.TRUE.equals(v) && !branched) {
                        // Always taken, and nothing before it is: straight-line code, and what follows it never runs.
                        return block(i.blocks.get(k));
                    }
                    branched = true;
                    block(i.blocks.get(k));
                    changed.addAll(writes(i.blocks.get(k)));
                    // Always taken once reached: the branches after it never run.
                    whole = Boolean.TRUE.equals(v);
                }
                restore(before);
                if (!whole) {
                    if (!branched) return block(i.elseBlock);
                    if (i.elseBlock != null) {
                        block(i.elseBlock);
                        changed.addAll(writes(i.elseBlock));
                    }
                }
                merge(before, changed);
            }
            case Match m -> {
                scan(m.subject);
                Snapshot before = snapshot();
                Set<LocalVar> changed = new HashSet<>();
                boolean branched = false;
                for (Arm a : m.arms) {
                    restore(before);
                    Reach r = reach(a.pattern(), a.guard(), m.subject);
                    if (a.guard() != null) changed.addAll(writes(a.guard()));
                    // An arm a known subject or a known guard rules out never runs.
                    if (r == Reach.NEVER) continue;
                    if (r == Reach.ALWAYS && !branched) {
                        // Taken, and no arm before it is: straight-line code, and the arms after it never run.
                        forgetAll(changed);
                        return block(a.body());
                    }
                    branched = true;
                    block(a.body());
                    changed.addAll(writes(a.body()));
                    // Taken once reached: the arms after it never run.
                    if (r == Reach.ALWAYS) break;
                }
                merge(before, changed);
            }
            case Destructure d -> {
                scan(d.init);
                forget(s);
                if (d.elseBlock != null) {
                    // It leaves: what it changes is not seen after the let.
                    Snapshot before = snapshot();
                    block(d.elseBlock);
                    restore(before);
                }
            }
            case While w -> {
                // The limit is evaluated once, before the loop; the condition before each iteration.
                scan(w.limit);
                forgetAll(writes(w.body));
                forgetAll(writes(w.cond));
                if (w.guard != null) forgetAll(writes(w.guard));
                scan(w.cond);
                if (w.guard != null) scan(w.guard);
                if (w.pattern == null && Boolean.FALSE.equals(values.get(w.cond))) return false;
                loopBody(w.body);
            }
            case For f -> {
                Call pieces = f.from instanceof Call c && c.builtin != null && f.to == null ? c : null;
                if (pieces != null) {
                    // `for w in windows(xs, k)`, split, words, chars: the loop takes the pieces one at a time, and the call
                    // is not a value of its own.
                    values.put(pieces, UNKNOWN);
                    for (Arg a : pieces.args) scan(a.expr());
                    partial(pieces);
                } else {
                    scan(f.from);
                }
                if (f.to != null) scan(f.to);
                if (f.step != null) {
                    scan(f.step);
                    Object v = values.get(f.step);
                    PrimKind k = f.var == null ? null : Type.kind(f.var.type);
                    if (v instanceof Long n && k != null && (k.signed ? n <= 0 : n == 0)) {
                        report(Code.R0013, f.step.span, "this for loop always traps (R0013) when it starts: its step is "
                            + named(f.step, show(k, n)) + ", and a step must be positive", "use a step of 1 or more");
                    }
                }
                forgetAll(writes(f.body));
                if (f.inPlace) forgetAll(rootSet(f.source()));
                // A loop over a known empty range or collection never runs its body.
                if (!empty(f)) loopBody(f.body);
            }
            case Assert a -> {
                scan(a.cond);
                if (Boolean.FALSE.equals(values.get(a.cond))) {
                    report(Code.R0005, a.span, "this assert always fails (R0005): `" + text.apply(a.cond) + "` is false on every run",
                        "fix the condition, or remove the assert");
                }
            }
            case Return r -> {
                scan(r.value);
                return true;
            }
            case Break b -> {
                scan(b.value);
                return true;
            }
            case Continue c -> {
                return true;
            }
        }
        return false;
    }

    /** Looks at the body of a loop, which may not run at all: what it leaves known is not known after the loop. */
    private void loopBody(Block body) {
        Snapshot before = snapshot();
        block(body);
        restore(before);
    }

    // =================================================================== what is known where

    /** The variables known at a point, with their values. */
    private record Snapshot(Set<LocalVar> known, Object[] slots) {}

    private Snapshot snapshot() {
        return new Snapshot(new HashSet<>(known), slots.clone());
    }

    private void restore(Snapshot s) {
        known.clear();
        known.addAll(s.known);
        System.arraycopy(s.slots, 0, slots, 0, slots.length);
    }

    /** After branches: what was known before them, but for what any of them may change. */
    private void merge(Snapshot before, Set<LocalVar> changed) {
        restore(before);
        forgetAll(changed);
    }

    private void forgetAll(Collection<LocalVar> vs) {
        known.removeAll(vs);
    }

    /** What statement s may change is no longer known. */
    private void forget(Stmt s) {
        forgetAll(writes(s));
    }

    /** Whether a variable's value can be followed: one of this frame's own, not too large to hold here. */
    private static boolean trackable(LocalVar v) {
        return !v.byRef && Layout.size(v.type) <= BYTES;
    }

    /** Whether e is a call that changes a `mut` argument. */
    private static boolean mutCall(Expr e) {
        return e instanceof Call c && c.args.stream().anyMatch(Arg::mut);
    }

    /**
     * Whether e can run before the run: its value is known, or it is a call of a builtin (not panic) or of a function of
     * the program whose arguments, the `mut` ones included, are.
     */
    private boolean runnable(Expr e) {
        if (e instanceof Call c && c.asExpr == null && (c.builtin != null ? !c.builtin.pure && c.builtin != Builtin.PANIC
            : c.fn != null && !c.fn.host)) {
            return c.args.stream().allMatch(a -> (a.mut() ? placeKnown(a.expr()) : evaluable(a.expr())));
        }
        return evaluable(e);
    }

    /** Whether the place p is in a known variable of this frame: a name, or a field or element of one at a known index. */
    private boolean placeKnown(Expr p) {
        LocalVar root = root(p);
        return root != null && known.contains(root) && trackable(root) && Checker.isConst(p, false, known::contains);
    }

    /**
     * Whether all the statement s reads is known, so that it can run before the run: each variable it reads but does not
     * declare, and each it changes is one of this frame's own.
     */
    private boolean wholeRunnable(Stmt s) {
        Vars v = new Vars();
        v.stmt(s);
        if (v.opaque) return false;
        for (LocalVar r : v.reads) if (!v.declared.contains(r) && !known.contains(r)) return false;
        for (LocalVar w : writes(s)) if (w.byRef) return false;
        return true;
    }

    /** What running a statement made of: it ran to its end, left the block, trapped (reported), or is not known. */
    private enum Outcome { NORMAL, LEFT, TRAPPED, UNKNOWN }

    /** In a slot the statement may set: it did not, if this is still there after it ran. */
    private static final Object UNSET = new Object();

    /**
     * Runs s on the known values, as a run would; each variable it sets then holds what it leaves in it. A sure trap is
     * reported, and what s may change is no longer known; past the budget, or for a trap that is not sure, nothing is
     * changed (UNKNOWN), and the caller looks at s part by part.
     */
    private Outcome run(Stmt s) {
        Set<LocalVar> changed = writes(s);
        if (s instanceof Let l) changed.add(l.var);
        if (left <= 0) return Outcome.UNKNOWN;
        Meter meter = new Meter(Math.min(STEPS, left));
        // What s changes is a copy: the values known before it may be those of a snapshot.
        Object[] frame = slots.clone();
        try {
            for (LocalVar v : changed) frame[v.slot] = known.contains(v) ? Values.copy(slots[v.slot], meter) : UNSET;
            boolean normal = Interpreter.runKnown(diags.source(), s, frame, meter, made);
            for (LocalVar v : changed) {
                if (frame[v.slot] == UNSET || frame[v.slot] == null || !trackable(v)) {
                    known.remove(v);
                    continue;
                }
                slots[v.slot] = frame[v.slot];
                known.add(v);
            }
            return normal ? Outcome.NORMAL : Outcome.LEFT;
        } catch (Trap t) {
            if (!sure(t.code)) return Outcome.UNKNOWN;
            Span at = t.span != null ? t.span : s.span;
            if (at.equals(s.span) && s instanceof Loop) {
                report(t.code, at, "this " + (s instanceof While ? "while" : "for") + " loop always traps (" + t.code + "): "
                    + t.getMessage(), t.hint());
            } else {
                always(t.code, at, t.getMessage(), t.hint());
            }
        } catch (Interpreter.InCall c) {
            if (!sure(c.trap.code)) return Outcome.UNKNOWN;
            inCall(c);
        } finally {
            left -= Math.min(meter.steps(), left);
        }
        forgetAll(changed);
        return Outcome.TRAPPED;
    }

    /**
     * E0901 at the call that leads to a trap inside a function of the program, once every function is looked at: not
     * when that trap is one reported on its own, where it is, which says all there is to fix.
     */
    private void inCall(Interpreter.InCall c) {
        if (c.trap.code != expected) calls.add(c);
    }

    private final List<Interpreter.InCall> calls = new ArrayList<>();

    /** ", at 5:12, in fn front": where the trap of a call is, or "" when it is at the call itself. */
    private String where(Interpreter.InCall c) {
        if (c.function == null) return "";
        String in = c.function.startsWith("fn closure at ") ? "the closure written at " + c.function.substring(14) : c.function;
        return ", at " + c.trap.span.where(diags.source()) + ", in " + in;
    }

    private void reportCalls() {
        expected = null;
        for (Interpreter.InCall c : calls) {
            if (c.function != null && reported.contains(key(c.trap.span, c.trap.code))) continue;
            always(c.trap.code, c.call, c.trap.getMessage() + where(c), c.trap.hint());
        }
    }

    /** The variables a statement reads and those it declares; opaque when it has what the checker cannot run. */
    private static final class Vars {
        final Set<LocalVar> reads = new HashSet<>();
        final Set<LocalVar> declared = new HashSet<>();
        boolean opaque;

        Set<LocalVar> readsOf(Expr e) {
            expr(e);
            return reads;
        }

        void block(Block b) {
            if (b != null) for (Stmt s : b.stmts()) stmt(s);
        }

        void stmt(Stmt s) {
            switch (s) {
                case Let l -> declared.add(l.var);
                case Destructure d -> pattern(d.pattern);
                case For f -> {
                    declared.add(f.var);
                    if (f.indexVar != null) declared.add(f.indexVar);
                }
                case While w -> {
                    if (w.pattern != null) pattern(w.pattern);
                }
                case Match m -> {
                    for (Arm a : m.arms) pattern(a.pattern());
                }
                default -> { }
            }
            if (s instanceof Assign a) {
                // `x = v` does not read x; `x += v`, `xs[i] = v` and `p.f = v` do.
                if (a.op == null && a.target instanceof Name) expr(a.value);
                else s.forEachPart(this::expr, this::block);
                return;
            }
            s.forEachPart(this::expr, this::block);
        }

        void expr(Expr e) {
            switch (e) {
                case Name n when n.local != null -> reads.add(n.local);
                case Lambda l -> {
                    reads.addAll(l.fn.captures.values());
                    if (!l.fn.boundCaptures.isEmpty()) opaque = true;
                }
                case LoopExpr l -> stmt(l.loop);
                case MatchExpr m -> {
                    for (ExprArm a : m.arms) pattern(a.pattern());
                }
                case Call c when c.asExpr != null -> expr(c.asExpr);
                case Call c when c.fnParam != null -> opaque = true;
                case VariantCall v when v.asCall != null -> expr(v.asCall);
                case VariantCall v when v.asValueCall != null -> expr(v.asValueCall);
                default -> { }
            }
            for (Expr p : e.parts()) expr(p);
        }

        void pattern(Pattern p) {
            switch (p) {
                case BindPat b -> declared.add(b.var);
                case VariantPat v -> {
                    if (v.args != null) v.args.forEach(this::pattern);
                }
                case TuplePat t -> t.elems.forEach(this::pattern);
                case ListPat l -> {
                    l.prefix.forEach(this::pattern);
                    l.suffix.forEach(this::pattern);
                }
                case StructPat st -> st.fields.forEach(this::pattern);
                case OrPat o -> o.alts.forEach(this::pattern);
                default -> { }
            }
        }
    }

    /** The variable of this frame that the place p is in, or null. */
    private static LocalVar root(Expr p) {
        return switch (p) {
            case Name n -> n.local;
            case FieldAccess f when f.constant == null && f.function == null && f.variant == null -> root(f.target);
            case Index ix -> root(ix.target);
            default -> null;
        };
    }

    private static Set<LocalVar> rootSet(Expr p) {
        Set<LocalVar> out = new HashSet<>();
        LocalVar r = p == null ? null : root(p);
        if (r != null) out.add(r);
        return out;
    }

    /** The variables that running s (or e, or b) may change: assigned, given as `mut`, or changed in place by a loop. */
    private static Set<LocalVar> writes(Stmt s) {
        Set<LocalVar> out = new HashSet<>();
        new Writes(out).stmt(s);
        return out;
    }

    private static Set<LocalVar> writes(Expr e) {
        Set<LocalVar> out = new HashSet<>();
        if (e != null) new Writes(out).expr(e);
        return out;
    }

    private static Set<LocalVar> writes(Block b) {
        Set<LocalVar> out = new HashSet<>();
        new Writes(out).block(b);
        return out;
    }

    private record Writes(Set<LocalVar> out) {
        void block(Block b) {
            if (b != null) for (Stmt s : b.stmts()) stmt(s);
        }

        void stmt(Stmt s) {
            if (s instanceof Assign a) add(a.target);
            if (s instanceof For f && f.inPlace) add(f.source());
            s.forEachPart(this::expr, this::block);
        }

        void expr(Expr e) {
            if (e instanceof Call c) for (Arg a : c.args) if (a.mut()) add(a.expr());
            if (e instanceof VariantCall v) for (Arg a : v.args) if (a.mut()) add(a.expr());
            if (e instanceof CallValue c) for (Arg a : c.args) if (a.mut()) add(a.expr());
            if (e instanceof Call c && c.asExpr != null) expr(c.asExpr);
            if (e instanceof VariantCall v && v.asCall != null) expr(v.asCall);
            if (e instanceof LoopExpr l) stmt(l.loop);
            for (Expr p : e.parts()) expr(p);
        }

        private void add(Expr place) {
            LocalVar r = place == null ? null : root(place);
            if (r != null) out.add(r);
        }
    }

    /**
     * Whether the while loop w never ends but by its limit: its condition is always true (a known true, or a `while let`
     * pattern that matches every value), and nothing in its body leaves it.
     */
    private boolean neverEnds(While w) {
        if (leaves(w.body)) return false;
        if (w.pattern != null) return w.guard == null && alwaysMatches(w.pattern, w.cond);
        // Only what the loop does not change can be known for every iteration.
        Set<LocalVar> changed = writes(w.body);
        for (LocalVar v : new Vars().readsOf(w.cond)) if (changed.contains(v) || !known.contains(v)) return false;
        return evaluable(w.cond) && Boolean.TRUE.equals(quietly(w.cond));
    }

    /** The value of the known e, or null when it traps or is past the budget, without reporting anything. */
    private Object quietly(Expr e) {
        if (left <= 0) return null;
        Meter meter = new Meter(Math.min(STEPS, left));
        try {
            return Interpreter.evalKnown(diags.source(), e, slots.clone(), meter, made);
        } catch (Trap | Interpreter.InCall x) {
            return null;
        } finally {
            left -= Math.min(meter.steps(), left);
        }
    }

    /** Whether pattern p matches every value of e, whatever e's variables hold: `Option.Some(x)` against `Option.Some(n)`. */
    private static boolean alwaysMatches(Pattern p, Expr e) {
        return switch (p) {
            case BindPat b -> true;
            case WildPat w -> true;
            case VariantPat vp when e instanceof VariantCall v && v.asCall == null && v.asValueCall == null
                && vp.variant != null && vp.variant == v.variant -> {
                if (vp.args == null) yield true;
                if (vp.args.size() != v.args.size()) yield false;
                for (int i = 0; i < vp.args.size(); i++) {
                    if (!(vp.args.get(i) instanceof BindPat || vp.args.get(i) instanceof WildPat)) yield false;
                }
                yield true;
            }
            default -> false;
        };
    }

    /** Whether a match arm, once reached, is surely not taken, may be, or surely is. */
    private enum Reach { NEVER, MAYBE, ALWAYS }

    /**
     * Whether the arm `pattern if guard` of a match on subject (already scanned) is taken when it is reached: NEVER when
     * the known subject does not match the pattern, or the guard is known false; ALWAYS when the pattern matches (the
     * subject's value is known and matches, or the pattern matches every value) and there is no guard or it is known
     * true. Scans the guard where the arm may be taken.
     */
    private Reach reach(Pattern pattern, Expr guard, Expr subject) {
        Object v = value(subject);
        Boolean matches = alwaysMatches(pattern, subject) ? Boolean.TRUE : v == null ? null : matchesKnown(pattern, v);
        if (Boolean.FALSE.equals(matches)) return Reach.NEVER;
        if (guard == null) return Boolean.TRUE.equals(matches) ? Reach.ALWAYS : Reach.MAYBE;
        scan(guard);
        Object g = values.get(guard);
        if (Boolean.FALSE.equals(g)) return Reach.NEVER;
        return Boolean.TRUE.equals(g) && Boolean.TRUE.equals(matches) ? Reach.ALWAYS : Reach.MAYBE;
    }

    /** Whether the known value v matches pattern p, or null if that cannot be told within the budget. */
    private Boolean matchesKnown(Pattern p, Object v) {
        if (left <= 0) return null;
        Meter meter = new Meter(Math.min(STEPS, left));
        try {
            return Interpreter.matchesKnown(p, v, slots.length, meter);
        } catch (RuntimeException e) {
            return null;
        } finally {
            left -= Math.min(meter.steps(), left);
        }
    }

    /** Whether the for loop f (its range or collection already scanned) is known to go through nothing. */
    private boolean empty(For f) {
        if (f.pieces() != null) return false;
        Object from = value(f.from);
        if (from == null) return false;
        if (f.to == null) {
            try {
                return Interpreter.lengthKnown(from) == 0;
            } catch (RuntimeException e) {
                return false;
            }
        }
        PrimKind k = f.var == null ? null : Type.kind(f.var.type);
        BigInteger a = k == null ? null : big(from, k);
        BigInteger b = k == null ? null : big(value(f.to), k);
        if (a == null || b == null) return false;
        int c = a.compareTo(b);
        return f.inclusive ? c > 0 : c >= 0;
    }

    /** Whether something in b can leave the loop it is the body of: a break, a return or `?`, anywhere in it. */
    private static boolean leaves(Block b) {
        boolean[] found = {false};
        new Object() {
            void block(Block x) {
                if (x != null) for (Stmt s : x.stmts()) stmt(s);
            }

            void stmt(Stmt s) {
                if (s instanceof Break || s instanceof Return) found[0] = true;
                s.forEachPart(this::expr, this::block);
            }

            void expr(Expr e) {
                if (e instanceof Try) found[0] = true;
                if (e instanceof LoopExpr l) stmt(l.loop);
                for (Expr p : e.parts()) expr(p);
            }
        }.block(b);
        return found[0];
    }

    // =================================================================== expressions

    /**
     * Scans e: evaluates it when its value is known, reporting a trap, and otherwise looks at what it is made of, then at
     * the operation itself, which may trap whatever the operands it does not know are.
     */
    private void scan(Expr e) {
        if (e == null || values.containsKey(e)) return;
        if (Type.isError(e.type)) return;
        if (evaluable(e)) {
            Object v = evaluate(e);
            if (v != SKIPPED) {
                values.put(e, v);
                return;
            }
        }
        values.put(e, UNKNOWN);
        switch (e) {
            case Call c when c.asExpr != null -> scan(c.asExpr);
            case VariantCall v when v.asCall != null -> scan(v.asCall);
            case VariantCall v when v.asValueCall != null -> scan(v.asValueCall);
            case LoopExpr l -> {
                stmt(l.loop);
                scan(l.otherwise);
            }
            case IfExpr i -> {
                scan(i.cond);
                Object c = values.get(i.cond);
                if (!Boolean.FALSE.equals(c)) scan(i.then);
                if (!Boolean.TRUE.equals(c)) scan(i.otherwise);
            }
            case MatchExpr m -> {
                scan(m.subject);
                for (ExprArm a : m.arms) {
                    Reach r = reach(a.pattern(), a.guard(), m.subject);
                    if (r == Reach.NEVER) continue;
                    scan(a.value());
                    // Taken once reached: the arms after it never run.
                    if (r == Reach.ALWAYS) break;
                }
            }
            case Binary b when b.op == BinOp.AND || b.op == BinOp.OR -> {
                scan(b.left);
                // `false and x`, `true or x`: x never runs.
                if (!Boolean.valueOf(b.op == BinOp.OR).equals(values.get(b.left))) scan(b.right);
            }
            default -> {
                for (Expr p : e.parts()) scan(p);
                partial(e);
            }
        }
    }

    /**
     * Whether e's value is known: made of known values by operators, builtins and calls of the program's functions (but
     * host fns), which run, within the budget, as they would in a run.
     */
    private boolean evaluable(Expr e) {
        return !(e instanceof Lambda) && Checker.isConst(e, true, known::contains) && !valueCall(e);
    }

    /** Whether e calls through the field of a value, `s.f(x)`, which {@link Checker#isConst} does not look into. */
    private static boolean valueCall(Expr e) {
        return switch (e) {
            case VariantCall v when v.asValueCall != null -> true;
            case VariantCall v when v.asCall != null -> valueCall(v.asCall);
            case Call c when c.asExpr != null -> valueCall(c.asExpr);
            default -> e.parts().stream().anyMatch(SureTraps::valueCall);
        };
    }

    /** The value of e, known before the run: UNKNOWN when it traps (reported), SKIPPED when it is too large or past the budget. */
    private Object evaluate(Expr e) {
        if (left <= 0) return SKIPPED;
        long need = Layout.add(Layout.size(e.type), Temporaries.expr(e));
        if (need > BYTES) return SKIPPED;
        Meter meter = new Meter(Math.min(STEPS, left));
        try {
            return Interpreter.evalKnown(diags.source(), e, slots.clone(), meter, made);
        } catch (Trap t) {
            if (!sure(t.code)) return SKIPPED;
            always(t.code, t.span != null ? t.span : e.span, t.getMessage(), t.hint());
            return UNKNOWN;
        } catch (Interpreter.InCall c) {
            if (!sure(c.trap.code)) return SKIPPED;
            inCall(c);
            return UNKNOWN;
        } finally {
            left -= Math.min(meter.steps(), left);
        }
    }

    /** Whether a trap of this code, met evaluating known values, is met on every run: not one of the host or budget. */
    private static boolean sure(Code c) {
        return switch (c) {
            case R0011, R0014, R0015, R0016, R0017, R0018, R0010 -> false;
            default -> true;
        };
    }

    /** The value of e if it is known, else null. */
    private Object value(Expr e) {
        Object v = e == null ? null : values.get(e);
        return v == UNKNOWN || v == SKIPPED ? null : v;
    }

    /** The operation e, some of whose operands are not known, may still trap whatever they are. */
    private void partial(Expr e) {
        switch (e) {
            case Binary b when Type.isInt(b.left.type) -> operator(b.op, b.left.type, b.right, b.span);
            case Index ix -> index(ix);
            case SliceExpr s -> slice(s);
            case Call c when c.builtin != null -> builtin(c);
            case Call c when c.fn != null && c.fn.host -> hostLimits(c);
            case Call c when c.fn != null -> requires(c);
            default -> { }
        }
    }

    /** `x / 0`, `x % 0`, `x << 64`, and the same as compound assignments: x of type t. */
    private void operator(BinOp op, Type t, Expr right, Span at) {
        Object v = value(right);
        if (v == null) return;
        if ((op == BinOp.DIV || op == BinOp.MOD) && isZero(v)) {
            always(Code.R0002, at, (op == BinOp.DIV ? "it divides by " : "it takes the remainder by ") + named(right, "0"),
                "divide by a value that cannot be 0, or check it first");
        } else if (op == BinOp.SHL || op == BinOp.SHR) {
            PrimKind k = Type.kind(t);
            BigInteger n = big(v, Type.kind(right.type));
            if (k != null && n != null && (n.signum() < 0 || n.compareTo(BigInteger.valueOf(k.bits)) >= 0)) {
                always(Code.R0012, at, "it shifts by " + named(right, n.toString()) + ", out of range for " + k.name + " (0.."
                    + (k.bits - 1) + ")", "shift by 0 to " + (k.bits - 1));
            }
        }
    }

    /** `xs[i]` with i known: negative, or past the length of an array or the capacity of a list, deque or str. */
    private void index(Index ix) {
        Object v = value(ix.index);
        if (!(v instanceof Long i)) return;
        long room = room(ix.target.type);
        if (room < 0) return;
        PrimKind k = Type.kind(ix.index.type);
        // An index of a u64 past the largest long is negative here, and traps as one.
        if (i < 0 || i >= room) {
            always(Code.R0003, ix.span, "index " + show(k, i) + " is out of bounds for a " + ix.target.type + ", which "
                    + (ix.target.type instanceof Type.ArrayT ? "has " + room + " elements" : "holds at most " + room),
                "use an index from 0 to " + (room - 1));
        }
    }

    /** `xs[a..b]` with a or b known: outside 0 to the capacity, or a > b. */
    private void slice(SliceExpr s) {
        long room = room(s.target.type);
        if (room < 0) return;
        Object from = value(s.from);
        Object to = value(s.to);
        String why = null;
        for (Object v : new Object[] {from, to}) {
            if (v instanceof Long n && (n < 0 || n > room)) why = n + " is outside 0 to " + room + ", all a " + s.target.type + " can hold";
        }
        if (why == null && from instanceof Long a && to instanceof Long b && a > b) why = "it starts after it ends";
        if (why != null) always(Code.R0003, s.span, why, "slice from..to with 0 <= from <= to <= len");
    }

    /** The most elements or bytes a value of type t may hold, where indexes must be below; -1 for a map or other. */
    private static long room(Type t) {
        return switch (t) {
            case Type.ArrayT a -> a.len();
            case Type.ListT l -> l.cap();
            case Type.DequeT d -> d.cap();
            case Type.Str s -> s.cap();
            default -> -1;
        };
    }

    /** A call of a builtin with an argument known to be outside what it takes, whatever its other arguments are. */
    private void builtin(Call c) {
        List<Arg> args = c.args;
        Builtin b = c.builtin;
        switch (b) {
            case POW -> {
                if (!Type.isFloat(c.type) && args.size() == 2 && value(args.get(1).expr()) instanceof Long n && n < 0
                    && Type.kind(args.get(1).expr().type).signed) {
                    domain(c, "the exponent " + n + " is negative", "use an exponent of 0 or more");
                }
            }
            case CLAMP -> {
                if (args.size() != 3) return;
                Object lo = value(args.get(1).expr());
                Object hi = value(args.get(2).expr());
                PrimKind k = Type.kind(c.type);
                boolean bad = lo instanceof Double dl && hi instanceof Double dh ? !(dl <= dh)
                    : lo instanceof Long l && hi instanceof Long h && k != null && (k.signed ? l > h : Long.compareUnsigned(l, h) > 0);
                if (bad) domain(c, "its bounds are lo > hi", "give lo <= hi");
            }
            case ROUND, FIXED -> {
                if (args.size() == 2) range(c, args.get(1), 0, alang.interp.Format.MAX_DECIMALS, "decimals");
            }
            case TO_BASE, PARSE_I64 -> {
                if (args.size() == 2) range(c, args.get(1), 2, 36, "a base");
            }
            case REPEAT -> {
                if (args.size() == 2) range(c, args.get(1), 0, alang.interp.Format.MAX_PAD, "a count");
            }
            case PAD_LEFT, PAD_RIGHT, PAD_CENTER -> {
                if (args.size() < 2) return;
                Expr w = args.get(1).expr();
                // A negative width pads nothing; past MAX_PAD (or a u64 past the largest long) traps.
                if (value(w) instanceof Long n && (Type.kind(w.type).signed ? n > alang.interp.Format.MAX_PAD
                    : n < 0 || n > alang.interp.Format.MAX_PAD)) {
                    domain(c, "the width " + show(Type.kind(w.type), n) + " is more than " + alang.interp.Format.MAX_PAD,
                        "pad to at most " + alang.interp.Format.MAX_PAD + " bytes");
                }
            }
            case SPLIT, SPLIT_ONCE, RSPLIT_ONCE -> {
                if (args.size() == 2) emptyPattern(c, args.get(1).expr(), "separator");
            }
            case REPLACE -> {
                if (args.size() == 3) emptyPattern(c, args.get(1).expr(), "pattern");
            }
            case COUNT -> {
                if (args.size() == 2 && args.get(0).expr().type instanceof Type.Str) emptyPattern(c, args.get(1).expr(), "pattern");
            }
            case DAYS_IN_MONTH -> {
                if (args.size() == 2 && value(args.get(1).expr()) instanceof Long m && (m < 1 || m > 12)) {
                    domain(c, "the month " + m + " is not 1 to 12", "give a month from 1 to 12");
                }
            }
            case DIV_EUCLID, REM_EUCLID, DIV_ROUND, DIV_CEIL -> {
                if (args.size() == 2 && isZero(value(args.get(1).expr()))) {
                    always(Code.R0002, c.span, "it divides by " + named(args.get(1).expr(), "0"),
                        "divide by a value that cannot be 0, or check it first");
                }
            }
            case MUL_MOD -> {
                if (args.size() == 3 && signum(args.get(2).expr()) <= 0) {
                    domain(c, "its modulus is not above 0", "give a modulus of 1 or more");
                }
            }
            case MOD_INVERSE -> {
                if (args.size() == 2 && signum(args.get(1).expr()) <= 0) {
                    domain(c, "its modulus is not above 0", "give a modulus of 1 or more");
                }
            }
            case POW_MOD -> {
                if (args.size() != 3) return;
                if (signum(args.get(1).expr()) == -1) domain(c, "its exponent is negative", "give an exponent of 0 or more");
                else if (signum(args.get(2).expr()) <= 0) domain(c, "its modulus is not above 0", "give a modulus of 1 or more");
            }
            case WINDOWS, CHUNKS -> {
                if (args.size() != 2) return;
                Expr k = args.get(1).expr();
                if (value(k) instanceof Long n && (Type.kind(k.type).signed ? n < 1 : n == 0)) {
                    domain(c, "the size " + n + " is below 1", "give a size of 1 or more");
                }
            }
            case MIN_BY, MAX_BY -> {
                // Not evaluated, as it calls a function of the program; an empty list traps before any call.
                if (!args.isEmpty() && value(args.get(0).expr()) instanceof Values.ListV xs && xs.len == 0) {
                    domain(c, "the list is empty", "check that it is not empty first, or use a list that is never empty");
                }
            }
            case PERCENTILE -> {
                if (args.size() == 2 && value(args.get(1).expr()) instanceof Double p && !(p >= 0.0 && p <= 100.0)) {
                    domain(c, "the percentile " + p + " is not 0.0 to 100.0", "give a percentile from 0.0 to 100.0");
                }
            }
            case PARSE_DECIMAL, FORMAT_DECIMAL -> {
                if (args.size() == 2) range(c, args.get(1), 0, 18, "decimals");
            }
            case PUSH_CHAR -> {
                if (args.size() == 2 && value(args.get(1).expr()) instanceof Long cp) {
                    boolean signed = Type.kind(args.get(1).expr().type).signed;
                    boolean scalar = !(signed && cp < 0) && Long.compareUnsigned(cp, 0x10FFFF) <= 0 && (cp < 0xD800 || cp > 0xDFFF);
                    if (!scalar) domain(c, cp + " is not a Unicode code point", "give a code point from 0 to 1114111, not 55296 to 57343");
                }
            }
            case TRUNCATE -> {
                if (args.size() < 2) return;
                Expr m = args.get(1).expr();
                Object suffix = args.size() == 3 ? value(args.get(2).expr()) : new Values.StrV(new byte[0], 0);
                if (value(m) instanceof Long max && suffix instanceof Values.StrV s) {
                    long most = Type.kind(m.type) == PrimKind.U64 && max < 0 ? Long.MAX_VALUE : max;
                    if (most < s.len) domain(c, "the length " + most + " is below the suffix's, " + s.len, "keep at least len(suffix) bytes");
                }
            }
            case APPEND -> {
                if (args.size() < 2 || !(args.get(0).expr().type instanceof Type.Str target)) return;
                long total = 0;
                for (int i = 1; i < args.size(); i++) {
                    if (value(args.get(i).expr()) instanceof Values.StrV s && args.get(i).expr().type instanceof Type.Str) total += s.len;
                }
                if (total > target.cap()) {
                    always(Code.R0004, c.span, "it appends " + total + " bytes of known text to a " + target,
                        "use a str with room for the text");
                }
            }
            case RE_MATCH, RE_FIND, RE_CAPTURES, RE_REPLACE, RE_SPLIT, RE_GROUP -> {
                int at = b == Builtin.RE_GROUP ? 0 : 1;
                if (args.size() <= at || args.get(at).expr() instanceof StrLit) return;
                if (value(args.get(at).expr()) instanceof Values.StrV p) {
                    try {
                        alang.interp.Regex.compile(p.b, p.len, b == Builtin.RE_CAPTURES);
                    } catch (alang.interp.Regex.BadPattern x) {
                        domain(c, "its pattern is not a valid regular expression: " + x.getMessage() + " at byte " + x.at,
                            "fix the pattern");
                    }
                }
            }
            case GLOB_MATCH, CIDR_CONTAINS -> {
                int at = b == Builtin.CIDR_CONTAINS ? 0 : 1;
                if (args.size() != 2 || args.get(at).expr() instanceof StrLit) return;
                if (value(args.get(at).expr()) instanceof Values.StrV p) {
                    String why = b == Builtin.CIDR_CONTAINS
                        ? (alang.interp.Toolkit.parseCidr(p.b, p.len) == null ? "its network is not one, such as 10.0.0.0/8" : null)
                        : alang.interp.Toolkit.globProblem(p.b, p.len);
                    if (why != null) domain(c, b == Builtin.CIDR_CONTAINS ? why : "its pattern is not valid: " + why, "fix it");
                }
            }
            case UUID_V5 -> {
                if (args.size() == 2 && !(args.get(0).expr() instanceof StrLit) && value(args.get(0).expr()) instanceof Values.StrV ns
                    && !alang.interp.Toolkit.isUuid(ns.b, ns.len)) {
                    domain(c, "its namespace is not a UUID", "give 8-4-4-4-12 hexadecimal digits");
                }
            }
            case FORMAT_DATETIME -> {
                if (args.size() == 2 && !(args.get(1).expr() instanceof StrLit) && value(args.get(1).expr()) instanceof Values.StrV z
                    && alang.interp.TimeZones.find(z.b, z.len) < 0) {
                    domain(c, "it has no time zone of that name", "name an IANA zone, such as \"Europe/Warsaw\" or \"UTC\"");
                }
            }
            default -> { }
        }
    }

    /** R0013 unless the known integer argument a of c is lo to hi. */
    private void range(Call c, Arg a, long lo, long hi, String what) {
        if (value(a.expr()) instanceof Long n && (n < lo || n > hi)) {
            domain(c, "it needs " + what + " from " + lo + " to " + hi + ", found " + show(Type.kind(a.expr().type), n),
                "give " + what + " from " + lo + " to " + hi);
        }
    }

    private void emptyPattern(Call c, Expr p, String what) {
        if (value(p) instanceof Values.StrV s && s.len == 0) domain(c, "its " + what + " is empty", "give a " + what + " of one byte or more");
    }

    private void domain(Call c, String why, String hint) {
        always(Code.R0013, c.span, why, hint);
    }

    /** E0901 for the operation at {@code at}, which traps (code) on every run that reaches it, for the reason why. */
    private void always(Code trap, Span at, String why, String hint) {
        report(trap, at, "`" + quote(at) + "` always traps (" + trap + "): " + why, hint);
    }

    /** "0" for a literal 0, "`zero`, which is 0" for a name or expression whose value is 0. */
    private String named(Expr e, String value) {
        String t = text.apply(e);
        return t.equals(value) ? value : "`" + t + "`, which is " + value;
    }

    /** A call of a host fn that passes one of its limits whatever was called before it (SPEC §10.4). */
    private void hostLimits(Call c) {
        FnDecl f = c.fn;
        for (HostLimit l : f.hostLimits) {
            if (l.param() < 0) {
                if (l.max() == 0) {
                    always(Code.R0017, c.span, "host fn `" + f.name + "` allows no calls, `" + source(l.span()) + "`",
                        "raise the limit, or do not call it");
                }
            } else if (l.param() < c.args.size() && value(c.args.get(l.param()).expr()) instanceof Long v) {
                boolean signed = Type.kind(f.paramVars.get(l.param()).type).signed;
                long add = signed && v < 0 ? -v : v;
                if (Long.compareUnsigned(add, l.max()) > 0) {
                    always(Code.R0017, c.span, named(c.args.get(l.param()).expr(), show(Type.kind(f.paramVars.get(l.param()).type), v))
                            + " alone passes the limit of host fn `" + f.name + "`, `" + source(l.span()) + "`",
                        "pass a smaller value, or raise the limit");
                }
            }
        }
    }

    /** A call of a function of the program whose arguments are known: its `requires`, evaluated as the call would. */
    private void requires(Call c) {
        FnDecl f = c.fn;
        if (f.requires.isEmpty() || f.generic() || c.args.size() != f.paramVars.size()) return;
        Object[] frame = new Object[f.locals.size()];
        Set<LocalVar> params = new HashSet<>();
        for (int i = 0; i < c.args.size(); i++) {
            Arg a = c.args.get(i);
            Object v = a.mut() ? null : value(a.expr());
            if (v == null) return;
            LocalVar p = f.paramVars.get(i);
            try {
                frame[p.slot] = Values.coerce(v, p.type, new Meter(0));
            } catch (Trap t) {
                return;
            }
            params.add(p);
        }
        for (Expr r : f.requires) {
            if (!Checker.isConst(r, true, params::contains) || left <= 0) continue;
            Meter meter = new Meter(Math.min(STEPS, left));
            try {
                if (Boolean.FALSE.equals(Interpreter.evalKnown(diags.source(), r, frame.clone(), meter))) {
                    always(Code.R0006, c.span, "it fails the precondition of `" + f.name + "`, requires " + text.apply(r),
                        "pass arguments that `" + f.name + "` requires, or check them first");
                    return;
                }
            } catch (Trap t) {
                // Evaluating the requires traps: so does every such call, before the callee runs.
                if (sure(t.code)) {
                    always(t.code, c.span, "checking the precondition of `" + f.name + "`: " + t.getMessage(), t.hint());
                    return;
                }
            } catch (Interpreter.InCall x) {
                // A function the requires calls traps: so does every such call, before the callee runs.
                if (sure(x.trap.code)) {
                    always(x.trap.code, c.span, "checking the precondition of `" + f.name + "`: " + x.trap.getMessage() + where(x),
                        x.trap.hint());
                    return;
                }
            } finally {
                left -= Math.min(meter.steps(), left);
            }
        }
    }

    // =================================================================== reporting

    private void report(Code trap, Span at, String message, String hint) {
        // A test written `traps CODE` means that trap.
        if (trap == expected) return;
        if (!reported.add(key(at, trap))) return;
        diags.error(Code.E0901, at, message, hint);
    }

    private static String key(Span at, Code trap) {
        return at + "+" + at.length() + " " + (at.file() == null ? "" : at.file().path) + " " + trap;
    }

    /** The source text at s on one line, without the `;` that ends a statement. */
    private String quote(Span s) {
        String t = source(s).strip();
        if (t.endsWith(";")) t = t.substring(0, t.length() - 1);
        int nl = t.indexOf('\n');
        return nl < 0 ? t : t.substring(0, nl).strip() + " ...";
    }

    private String source(Span s) {
        return (s.file() != null ? s.file() : diags.source()).text(s);
    }

    private static boolean isZero(Object v) {
        return v instanceof Long n ? n == 0 : v instanceof BigInteger b && b.signum() == 0;
    }

    /** -1, 0 or 1 for a known integer e by its type's sign, or 2 when it is not known. */
    private int signum(Expr e) {
        Object v = value(e);
        BigInteger n = v == null ? null : big(v, Type.kind(e.type));
        return n == null ? 2 : n.signum();
    }

    /** The integer v of kind k (a long holds a u64 as its bits), or null for one that is not an integer. */
    private static BigInteger big(Object v, PrimKind k) {
        if (v instanceof BigInteger b) return b;
        if (!(v instanceof Long n)) return null;
        return k == PrimKind.U64 && n < 0 ? new BigInteger(Long.toUnsignedString(n)) : BigInteger.valueOf(n);
    }

    private static String show(PrimKind k, long n) {
        return k == PrimKind.U64 ? Long.toUnsignedString(n) : Long.toString(n);
    }
}
