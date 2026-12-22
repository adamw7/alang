package alang.verify;

import alang.ast.Ast.*;
import alang.ast.Builtin;
import alang.diag.Code;
import alang.diag.Span;
import alang.interp.Interpreter;
import alang.interp.Trap;
import alang.types.PrimKind;
import alang.types.Type;
import java.io.OutputStream;
import java.math.BigInteger;
import java.util.*;

/**
 * The static verifier of `alang verify`: it proves, for every input, that run-time checks of a program can never
 * fail. ALang checks contracts and arithmetic as the program runs and traps with a fixed code when one fails; each
 * such check is here an obligation, which the verifier proves from what holds where the check is made.
 *
 * <p>Each function is verified on its own, for every argument its `requires` clauses admit (so a proof holds for
 * every caller), by symbolic execution: a value is a term over integer variables, a path condition the facts that
 * hold on the way, and where paths meet they are merged into one, with a disjunction of their facts. A call of a
 * function is its contract: its `requires` is an obligation at the call, its `ensures` a fact afterwards. That is
 * sound however the callee is written, as ALang checks both at run time: after a call returns, its `ensures` held.
 * For the same reason a check, once made, is a fact for what follows it.
 *
 * <p>A loop is cut at its head: what its body changes is forgotten, except what invariants say. The verifier infers
 * them, Houdini style: it guesses simple ones (a variable never falls below its value before the loop, never rises
 * above it, never by more than one per iteration, stays at or below another variable; a list's length likewise),
 * runs the body once assuming them, drops those the body does not keep, and repeats until all that remain are kept.
 *
 * <p>The checks it proves: integer overflow, including negation, division and conversions (R0001, R0009), division
 * by zero (R0002), indexes and slices of arrays, lists, strs and deques (R0003), room for push and push_front and for
 * a str or list given a capacity (R0004), assert and assert_eq (R0005), every call's `requires` (R0006), every
 * `ensures` (R0007), and shift amounts and pop or pop_front from an empty list, str or deque (R0012). Not the checks
 * inside builtins (a sum that overflows, a missing map key, a str that is not a number), loop limits or the step
 * budget, which it leaves to tests and fuzzing.
 */
public final class Verifier {
    private Verifier() {}

    /** Verifies every function of the program that has a body. */
    public static VerifyReport verify(Program program) {
        List<VerifyReport.Function> out = new ArrayList<>();
        for (FnDecl f : program.itemsOf(FnDecl.class)) {
            if (f.host || f.iface != null || f.closure != null) continue;
            List<FnDecl> runs = new ArrayList<>();
            if (f.generic()) {
                // A function of any capacity runs as its instances: each one is verified, the checks merged by place.
                for (FnDecl i : f.instances.values()) if (i.origin == f && i.closure == null) runs.add(i);
            } else {
                runs.add(f);
            }
            Map<String, VerifyReport.Check> checks = new LinkedHashMap<>();
            for (FnDecl r : runs) {
                for (VerifyReport.Check c : new Run(r).verify()) {
                    String key = c.span() + " " + c.code() + " " + c.what();
                    VerifyReport.Check old = checks.get(key);
                    if (old == null || old.proved() && !c.proved()) checks.put(key, c);
                }
            }
            List<VerifyReport.Check> sorted = new ArrayList<>(checks.values());
            sorted.sort(Comparator.comparingInt((VerifyReport.Check c) -> c.span().line()).thenComparingInt(c -> c.span().col()));
            out.add(new VerifyReport.Function(f, sorted));
        }
        return new VerifyReport(out);
    }

    // ==================================================================== path state

    /** The facts of a path, newest first: shared by the paths that branch from it. */
    private record Facts(Formula f, Facts prev) {}

    /** One path through a function: the values of its variables, and what holds on it. */
    private static final class State {
        Map<LocalVar, Sym> env;
        Facts facts;
        boolean dead;

        State(Map<LocalVar, Sym> env, Facts facts) {
            this.env = env;
            this.facts = facts;
        }

        State copy() {
            State s = new State(new LinkedHashMap<>(env), facts);
            s.dead = dead;
            return s;
        }

        void assume(Formula f) {
            if (f == Formula.TRUE) return;
            facts = new Facts(f, facts);
        }

        void become(State o) {
            env = o.env;
            facts = o.facts;
            dead = o.dead;
        }

        List<Formula> factList() {
            List<Formula> out = new ArrayList<>();
            for (Facts x = facts; x != null; x = x.prev) out.add(x.f);
            Collections.reverse(out);
            return out;
        }
    }

    /** The facts of {@code s} added since {@code base}, which must be an ancestor of them. */
    private static List<Formula> since(Facts s, Facts base) {
        List<Formula> out = new ArrayList<>();
        Facts x = s;
        while (x != base) {
            if (x == null) throw new IllegalStateException("not an ancestor");
            out.add(x.f);
            x = x.prev;
        }
        return out;
    }

    // ==================================================================== one function

    /** The verification of one function. */
    private static final class Run {
        private final FnDecl fn;
        private final Prover prover = new Prover();
        private int nextVar = 1;
        private int nextId = 1;
        /** The parameters' variables, by name in the counterexample, in the order of the parameters. */
        private final LinkedHashMap<Integer, String> labels = new LinkedHashMap<>();
        private final Set<Integer> boolVars = new HashSet<>();
        /** A number for each declaration that memo keys name, in the order they were first named. */
        private final Map<Object, Integer> ids = new IdentityHashMap<>();

        private int idOf(Object declaration) {
            return ids.computeIfAbsent(declaration, d -> ids.size());
        }

        /** Values that are the same wherever they are read: elements by version and index, results of pure calls. */
        private final Map<String, Sym> memo = new HashMap<>();
        /** Above zero while a callee's contract is read at a call: its own checks are the callee's to prove. */
        private int quiet;
        /** While a predicate is applied aside ({@link #apply}): the goals of the checks it makes, which a run must pass. */
        private List<Formula> sideGoals;
        /** For each version of a sequence: the `all(xs, f)` calls made on it, each true where its bool is. */
        private final Map<Integer, List<Universal>> universals = new HashMap<>();
        /** For each version of a sequence: the elements read from it, by index, in the order they were first read. */
        private final Map<Integer, List<Map.Entry<Linear, Sym>>> elementsRead = new HashMap<>();

        /** `all(xs, pred)` on one version of xs, true where {@code holds} is. */
        private record Universal(FnDecl pred, Formula holds) {}
        /** Obligations held back while a loop's invariants are not yet settled: only the last pass's count. */
        private final Deque<List<Pending>> buffers = new ArrayDeque<>();
        private final LinkedHashMap<String, VerifyReport.Check> checks = new LinkedHashMap<>();
        private final Deque<LoopCtx> loops = new ArrayDeque<>();

        private record Pending(Facts facts, Formula goal, Span span, Code code, String what) {}

        /** A loop being run: the states that go round again (end of body, continue) and those that leave it (break). */
        private static final class LoopCtx {
            final Loop loop;
            final List<State> again = new ArrayList<>();
            final List<State> out = new ArrayList<>();

            LoopCtx(Loop loop) {
                this.loop = loop;
            }
        }

        Run(FnDecl fn) {
            this.fn = fn;
        }

        List<VerifyReport.Check> verify() {
            State s = new State(new LinkedHashMap<>(), null);
            for (LocalVar p : fn.paramVars) s.env.put(p, fresh(p.type, s, p.name));
            for (Expr r : fn.requires) s.assume(formula(eval(r, s), s));
            execBlock(fn.body, s);
            if (!s.dead) checkEnsures(s, null, fn.body.span());
            return new ArrayList<>(checks.values());
        }

        // ---------------------------------------------------------------- variables and fresh values

        private int newVar(String label, boolean bool) {
            int v = nextVar++;
            if (label != null) {
                labels.put(v, label);
                if (bool) boolVars.add(v);
            }
            return v;
        }

        private Linear newTerm() {
            return Linear.var(newVar(null, false));
        }

        /** A value of type t about which nothing is known but its type; {@code label} names it in counterexamples. */
        private Sym fresh(Type t, State s, String label) {
            switch (t) {
                case Type.Prim p when p.kind() == PrimKind.BOOL -> {
                    Linear b = Linear.var(newVar(label, true));
                    s.assume(Formula.between(b, BigInteger.ZERO, BigInteger.ONE));
                    return new Sym.Bool(Formula.ge(b.plus(-1)));
                }
                case Type.Prim p when p.kind().isInt() -> {
                    Linear v = Linear.var(newVar(label, false));
                    s.assume(Formula.between(v, p.kind().min(), p.kind().max()));
                    return new Sym.Int(v, p.kind());
                }
                case Type.Str st -> {
                    return freshSeq(st.cap(), Type.U8, s, label);
                }
                case Type.ListT l -> {
                    return freshSeq(l.cap(), l.elem(), s, label);
                }
                case Type.DequeT d -> {
                    return freshSeq(d.cap(), d.elem(), s, label);
                }
                case Type.ArrayT a when a.len() >= 0 -> {
                    return new Sym.Seq(Linear.constant(a.len()), -1, nextId++, a.elem());
                }
                case Type.ArrayT a -> {
                    Linear len = Linear.var(newVar(label == null ? null : "len(" + label + ")", false));
                    s.assume(Formula.ge(len));
                    return new Sym.Seq(len, -1, nextId++, a.elem());
                }
                case Type.StructT st -> {
                    List<Sym> parts = new ArrayList<>();
                    for (Field f : st.decl().fields) parts.add(fresh(f.type, s, label == null ? null : label + "." + f.name));
                    return new Sym.Rec(parts);
                }
                case Type.TupleT tt -> {
                    List<Sym> parts = new ArrayList<>();
                    for (int i = 0; i < tt.elems().size(); i++) parts.add(fresh(tt.elems().get(i), s, label == null ? null : label + "." + i));
                    return new Sym.Rec(parts);
                }
                case Type.EnumT et -> {
                    Linear tag = newTerm();
                    s.assume(Formula.between(tag, BigInteger.ZERO, BigInteger.valueOf(et.decl().variants.size() - 1)));
                    return new Sym.Enum(tag, -1, List.of());
                }
                default -> {
                    return new Sym.Opaque(nextId++);
                }
            }
        }

        private Sym freshSeq(int cap, Type elem, State s, String label) {
            Linear len = Linear.var(newVar(label == null ? null : "len(" + label + ")", false));
            s.assume(cap >= 0 ? Formula.between(len, BigInteger.ZERO, BigInteger.valueOf(cap)) : Formula.ge(len));
            return new Sym.Seq(len, cap, nextId++, elem);
        }

        private Sym.Bool freshBool(State s) {
            return (Sym.Bool) fresh(Type.BOOL, s, null);
        }

        /** The value under {@code key}, made fresh of type t the first time. */
        private Sym memoized(String key, Type t, State s) {
            Sym v = memo.get(key);
            if (v == null) {
                v = fresh(t, s, null);
                memo.put(key, v);
            }
            return v;
        }

        /** Element {@code index} of a str, list, array or deque value. */
        private Sym element(Sym.Seq q, Linear index, State s) {
            String key = "el " + q.version() + " " + index;
            Sym known = memo.get(key);
            if (known != null) return known;
            Sym v = memoized(key, q.elem(), s);
            elementsRead.computeIfAbsent(q.version(), x -> new ArrayList<>()).add(Map.entry(index, v));
            for (Universal u : universals.getOrDefault(q.version(), List.of())) holdsOf(u, q, index, v, s);
            return v;
        }

        /** What `all(xs, pred)` being true says of the element at {@code index}: pred ran on it and gave true. */
        private void holdsOf(Universal u, Sym.Seq q, Linear index, Sym v, State s) {
            Applied a = apply(u.pred(), v, s);
            if (a == null) return;
            Formula inRange = Formula.and(Formula.ge(index), Formula.lt(index, q.len()));
            s.assume(Formula.implies(Formula.and(u.holds(), inRange), Formula.and(a.goals(), a.result())));
        }

        /**
         * pred(x) as a call made aside, on no path: {@code result} is what it returns, given that the run passes the
         * checks it makes ({@code goals}). What it defines on the way holds once those goals do, and is assumed so.
         * `all` stops at the first false, so a check that pred makes on a later element holds only if `all` got there;
         * nothing is assumed of it outright. Null for a pred that is not pure or does not take one argument.
         */
        private record Applied(Formula result, Formula goals) {}

        private static boolean applicable(FnDecl pred) {
            return pred.paramVars.size() == 1 && pure(pred) && pred.ret instanceof Type.Prim;
        }

        private Applied apply(FnDecl pred, Sym x, State s) {
            if (!applicable(pred)) return null;
            Map<LocalVar, Sym> env = new LinkedHashMap<>();
            env.put(pred.paramVars.get(0), fit(x, pred.paramVars.get(0).type));
            State aside = new State(env, null);
            List<Formula> savedGoals = sideGoals;
            sideGoals = new ArrayList<>();
            quiet++;
            try {
                Expr body = inlinable(pred);
                Formula r = body != null ? formula(eval(body, aside), aside)
                    : formula(memoized("call " + idOf(pred) + " " + x.key(), pred.ret, aside), aside);
                Formula goals = Formula.and(sideGoals);
                s.assume(Formula.implies(goals, Formula.and(aside.factList())));
                return new Applied(r, goals);
            } finally {
                quiet--;
                sideGoals = savedGoals;
            }
        }

        /** The most elements `all` is spelled out over, one by one, where the length is known. */
        private static final int MAX_SPELLED = 16;

        /**
         * `all(xs, pred)`: the same bool for the same version of xs. Where it is true, each element read from that
         * version satisfies pred ({@link #element}); where xs has a known length, it is true when each of its elements
         * does.
         */
        private Sym all(FnDecl pred, Sym.Seq q, State s) {
            Sym.Bool all = (Sym.Bool) memoized("all " + idOf(pred) + " " + q.version(), Type.BOOL, s);
            Universal u = new Universal(pred, all.f());
            List<Universal> known = universals.computeIfAbsent(q.version(), v -> new ArrayList<>());
            if (!known.contains(u)) {
                known.add(u);
                for (Map.Entry<Linear, Sym> e : List.copyOf(elementsRead.getOrDefault(q.version(), List.of()))) {
                    holdsOf(u, q, e.getKey(), e.getValue(), s);
                }
            }
            if (q.len().isConstant() && q.len().constant().compareTo(BigInteger.valueOf(MAX_SPELLED)) <= 0) {
                List<Formula> each = new ArrayList<>();
                for (int i = 0; i < q.len().constant().intValueExact(); i++) {
                    Applied a = apply(pred, element(q, Linear.constant(i), s), s);
                    each.add(Formula.and(a.goals(), a.result()));
                }
                s.assume(Formula.implies(Formula.and(each), all.f()));
            }
            return all;
        }

        /**
         * The expression a function returns, where its body is that one `return` and nothing else: a call of it can be
         * read as the expression, with the arguments in place of the parameters.
         */
        private static Expr inlinable(FnDecl f) {
            if (f.body == null || f.body.stmts().size() != 1 || !(f.body.stmts().get(0) instanceof Return r)) return null;
            return r.value;
        }

        /** The value as a formula: a bool's, or a fresh one for a value the verifier does not follow. */
        private Formula formula(Sym v, State s) {
            return v instanceof Sym.Bool b ? b.f() : freshBool(s).f();
        }

        private static Linear term(Sym v) {
            return switch (v) {
                case Sym.Int i -> i.term();
                case Sym.Seq q -> q.len();
                case null, default -> null;
            };
        }

        // ---------------------------------------------------------------- obligations

        /**
         * A check made at run time at {@code span}: an obligation to prove {@code goal} on this path, after which the
         * goal holds, as a run that failed it would have stopped there.
         */
        private void check(State s, Formula goal, Span span, Code code, String what) {
            if (sideGoals != null) sideGoals.add(goal);
            if (quiet == 0 && !s.dead) {
                Pending p = new Pending(s.facts, goal, span, code, what);
                if (buffers.isEmpty()) prove(p);
                else buffers.peek().add(p);
            }
            s.assume(goal);
        }

        private void prove(Pending p) {
            String key = p.span + " " + p.code + " " + p.what;
            VerifyReport.Check old = checks.get(key);
            if (old != null && !old.proved()) return;
            List<Formula> facts = new ArrayList<>();
            for (Facts x = p.facts; x != null; x = x.prev) facts.add(x.f);
            Collections.reverse(facts);
            Prover.Outcome o = prover.prove(facts, p.goal);
            VerifyReport.Check c;
            if (o.status() == Prover.Status.PROVED) {
                c = new VerifyReport.Check(p.span, p.code, p.what, VerifyReport.Status.PROVED, Map.of());
            } else {
                VerifyReport.Status status = o.model() != null && reproduces(o.model(), p) ? VerifyReport.Status.FAILS
                    : VerifyReport.Status.UNPROVED;
                c = new VerifyReport.Check(p.span, p.code, p.what, status, counterexample(o.model()));
            }
            checks.put(key, c);
        }

        /** The steps a run that confirms a counterexample may take. */
        private static final long CONFIRM_STEPS = 1_000_000;

        /**
         * Whether calling the function with the counterexample's arguments traps with the check's code at its place, so
         * that the check fails for certain. Only for a function whose parameters are all integers and bools, whose
         * values the counterexample gives in full; any other run (none, another trap, a host fn) confirms nothing.
         */
        private boolean reproduces(Map<Integer, BigInteger> model, Pending p) {
            if (labels.size() != fn.paramVars.size()) return false;
            Object[] args = new Object[fn.paramVars.size()];
            int i = 0;
            for (Map.Entry<Integer, String> l : labels.entrySet()) {
                LocalVar param = fn.paramVars.get(i);
                PrimKind k = Type.kind(param.type);
                if (k == null || k.isFloat || !l.getValue().equals(param.name)) return false;
                BigInteger v = model.getOrDefault(l.getKey(), BigInteger.ZERO);
                args[i++] = k == PrimKind.BOOL ? (Object) (v.signum() != 0) : k.wide() ? (Object) v : (Object) v.longValue();
            }
            try {
                new Interpreter(fn.span.file(), OutputStream.nullOutputStream(), CONFIRM_STEPS).call(fn, args, fn.span);
                return false;
            } catch (Trap t) {
                return t.code == p.code && p.span.equals(t.span);
            } catch (RuntimeException e) {
                return false;
            }
        }

        private Map<String, String> counterexample(Map<Integer, BigInteger> model) {
            Map<String, String> out = new LinkedHashMap<>();
            if (model == null) return out;
            for (Map.Entry<Integer, String> l : labels.entrySet()) {
                BigInteger v = model.getOrDefault(l.getKey(), BigInteger.ZERO);
                out.put(l.getValue(), boolVars.contains(l.getKey()) ? Boolean.toString(v.signum() != 0) : v.toString());
            }
            return Collections.unmodifiableMap(out);
        }

        private void checkRange(State s, Linear t, PrimKind k, Span span, Code code, String what) {
            check(s, Formula.between(t, k.min(), k.max()), span, code, what);
        }

        private static String text(Span span) {
            if (span == null || span.file() == null) return "?";
            String t = span.file().text(span).strip().replaceAll("\\s+", " ");
            // The span of `(a + b) / 2` starts inside its parenthesis: put back the ones it cut off, either side.
            int depth = 0, open = 0;
            for (int i = 0; i < t.length(); i++) {
                char ch = t.charAt(i);
                if (ch == '(') depth++;
                else if (ch == ')' && --depth < 0) {
                    open++;
                    depth = 0;
                }
            }
            t = "(".repeat(open) + t + ")".repeat(depth);
            return t.length() > 60 ? t.substring(0, 57) + "..." : t;
        }

        // ---------------------------------------------------------------- merging paths

        /**
         * The paths {@code live}, all branched from facts {@code base}, as one: a variable that differs between them
         * becomes a new value equal to each path's on that path, and the facts each added become one disjunction.
         * {@code values}, when given, are values (one per path) merged the same way into {@code merged[0]}.
         */
        private State merge(List<State> live, Facts base, List<Sym> values, Sym[] merged) {
            List<State> paths = new ArrayList<>();
            List<Sym> vals = new ArrayList<>();
            for (int i = 0; i < live.size(); i++) {
                if (live.get(i).dead) continue;
                paths.add(live.get(i));
                if (values != null) vals.add(values.get(i));
            }
            if (paths.isEmpty()) {
                State d = new State(new LinkedHashMap<>(), base);
                d.dead = true;
                if (merged != null) merged[0] = new Sym.Opaque(nextId++);
                return d;
            }
            if (paths.size() == 1) {
                if (merged != null) merged[0] = vals.isEmpty() ? null : vals.get(0);
                return paths.get(0);
            }
            List<List<Formula>> eqs = new ArrayList<>();
            for (int i = 0; i < paths.size(); i++) eqs.add(new ArrayList<>());
            Map<LocalVar, Sym> env = new LinkedHashMap<>();
            for (Map.Entry<LocalVar, Sym> e : paths.get(0).env.entrySet()) {
                List<Sym> syms = new ArrayList<>();
                for (State p : paths) syms.add(p.env.get(e.getKey()));
                if (syms.contains(null)) continue;
                env.put(e.getKey(), join(syms, eqs));
            }
            if (merged != null && !vals.isEmpty()) merged[0] = vals.contains(null) ? null : join(vals, eqs);
            List<Formula> cases = new ArrayList<>();
            for (int i = 0; i < paths.size(); i++) {
                List<Formula> c = since(paths.get(i).facts, base);
                c.addAll(eqs.get(i));
                cases.add(Formula.and(c));
            }
            State s = new State(env, base);
            s.assume(Formula.or(cases));
            return s;
        }

        /** One value for {@code syms}, a value per path; the facts that tie it to each are added to {@code eqs}. */
        private Sym join(List<Sym> syms, List<List<Formula>> eqs) {
            Sym first = syms.get(0);
            boolean same = true;
            for (Sym x : syms) same &= x.equals(first);
            if (same) return first;
            switch (first) {
                case Sym.Int i when allOf(syms, Sym.Int.class) -> {
                    Linear m = newTerm();
                    for (int k = 0; k < syms.size(); k++) eqs.get(k).add(Formula.eq(m, ((Sym.Int) syms.get(k)).term()));
                    return new Sym.Int(m, i.kind());
                }
                case Sym.Bool b when allOf(syms, Sym.Bool.class) -> {
                    Linear v = newTerm();
                    Formula f = Formula.ge(v.plus(-1));
                    for (int k = 0; k < syms.size(); k++) {
                        eqs.get(k).add(Formula.between(v, BigInteger.ZERO, BigInteger.ONE));
                        eqs.get(k).add(Formula.iff(f, ((Sym.Bool) syms.get(k)).f()));
                    }
                    return new Sym.Bool(f);
                }
                case Sym.Seq q when allOf(syms, Sym.Seq.class) -> {
                    Linear m = newTerm();
                    boolean sameVersion = true;
                    for (int k = 0; k < syms.size(); k++) {
                        Sym.Seq x = (Sym.Seq) syms.get(k);
                        eqs.get(k).add(Formula.eq(m, x.len()));
                        sameVersion &= x.version() == q.version();
                    }
                    return new Sym.Seq(m, q.cap(), sameVersion ? q.version() : nextId++, q.elem());
                }
                case Sym.Rec r when allOf(syms, Sym.Rec.class) -> {
                    List<Sym> parts = new ArrayList<>();
                    for (int p = 0; p < r.parts().size(); p++) {
                        List<Sym> ps = new ArrayList<>();
                        for (Sym x : syms) ps.add(((Sym.Rec) x).parts().get(p));
                        parts.add(join(ps, eqs));
                    }
                    return new Sym.Rec(parts);
                }
                case Sym.Enum e when allOf(syms, Sym.Enum.class) -> {
                    Linear m = newTerm();
                    boolean sameKnown = true;
                    for (int k = 0; k < syms.size(); k++) {
                        Sym.Enum x = (Sym.Enum) syms.get(k);
                        eqs.get(k).add(Formula.eq(m, x.tag()));
                        sameKnown &= x.known() == e.known() && x.payload().size() == e.payload().size();
                    }
                    if (sameKnown && e.known() >= 0) {
                        List<Sym> payload = new ArrayList<>();
                        for (int p = 0; p < e.payload().size(); p++) {
                            List<Sym> ps = new ArrayList<>();
                            for (Sym x : syms) ps.add(((Sym.Enum) x).payload().get(p));
                            payload.add(join(ps, eqs));
                        }
                        return new Sym.Enum(m, e.known(), payload);
                    }
                    return new Sym.Enum(m, -1, List.of());
                }
                default -> {
                    return new Sym.Opaque(nextId++);
                }
            }
        }

        private static boolean allOf(List<Sym> syms, Class<?> c) {
            for (Sym s : syms) if (!c.isInstance(s)) return false;
            return true;
        }

        // ---------------------------------------------------------------- statements

        private void execBlock(Block b, State s) {
            for (Stmt st : b.stmts()) {
                if (s.dead) return;
                exec(st, s);
            }
        }

        private void exec(Stmt st, State s) {
            switch (st) {
                case Let l -> s.env.put(l.var, fit(eval(l.init, s), l.var.type));
                case Destructure d -> destructure(d, s);
                case Assign a -> assign(a, s);
                case If i -> execIf(i, s);
                case While w -> execLoop(w, s);
                case For f -> execLoop(f, s);
                case Match m -> execMatch(m, s);
                case Break b -> {
                    if (b.value != null) eval(b.value, s);
                    LoopCtx c = loopCtx(b.target);
                    if (c != null) c.out.add(s.copy());
                    s.dead = true;
                }
                case Continue c -> {
                    LoopCtx ctx = loopCtx(c.target);
                    if (ctx != null) ctx.again.add(s.copy());
                    s.dead = true;
                }
                case Return r -> {
                    Sym v = r.value == null ? null : eval(r.value, s);
                    checkEnsures(s, v, r.span);
                    s.dead = true;
                }
                case Assert a -> {
                    Formula f = formula(eval(a.cond, s), s);
                    check(s, f, a.span, Code.R0005, "assert " + text(a.cond.span));
                }
                case ExprStmt x -> eval(x.expr, s);
            }
        }

        private LoopCtx loopCtx(Loop target) {
            if (target == null) return loops.peek();
            for (LoopCtx c : loops) if (c.loop == target) return c;
            return null;
        }

        /** The value as stored in a place of type t: a str or list takes that capacity. */
        private static Sym fit(Sym v, Type t) {
            if (v instanceof Sym.Seq q && (t instanceof Type.Str || t instanceof Type.ListT || t instanceof Type.DequeT)) {
                return new Sym.Seq(q.len(), Type.capacity(t), q.version(), q.elem());
            }
            return v;
        }

        private void checkEnsures(State s, Sym result, Span at) {
            if (fn.ensures.isEmpty()) return;
            State e = s.copy();
            if (fn.resultVar != null) e.env.put(fn.resultVar, result == null ? fresh(fn.ret, e, null) : fit(result, fn.ret));
            String where = at == fn.body.span() ? " at the end of `" + fn.name + "`" : " at the return on line " + at.line();
            for (Expr x : fn.ensures) {
                Formula f = formula(eval(x, e), e);
                check(e, f, x.span, Code.R0007, "ensures " + text(x.span) + where);
            }
        }

        private void destructure(Destructure d, State s) {
            Sym v = eval(d.init, s);
            if (d.elseBlock == null) {
                s.assume(pattern(d.pattern, v, d.init.type, s));
                return;
            }
            Facts base = s.facts;
            State other = s.copy();
            Formula m = pattern(d.pattern, v, d.init.type, s);
            s.assume(m);
            other.assume(m.negate());
            execBlock(d.elseBlock, other);
            State r = merge(List.of(s, other), base, null, null);
            s.become(r);
        }

        private void execIf(If st, State s) {
            Facts base = s.facts;
            List<State> outs = new ArrayList<>();
            for (int k = 0; k < st.conds.size(); k++) {
                Formula c = formula(eval(st.conds.get(k), s), s);
                State t = s.copy();
                t.assume(c);
                execBlock(st.blocks.get(k), t);
                outs.add(t);
                s.assume(c.negate());
            }
            if (st.elseBlock != null) execBlock(st.elseBlock, s);
            outs.add(s);
            s.become(merge(outs, base, null, null));
        }

        private void execMatch(Match m, State s) {
            Facts base = s.facts;
            Sym subject = eval(m.subject, s);
            List<State> outs = new ArrayList<>();
            for (Arm arm : m.arms) {
                State t = s.copy();
                Formula f = pattern(arm.pattern(), subject, m.subject.type, t);
                t.assume(f);
                Formula taken = f;
                if (arm.guard() != null) {
                    Formula g = formula(eval(arm.guard(), t), t);
                    t.assume(g);
                    taken = Formula.and(f, g);
                }
                execBlock(arm.body(), t);
                outs.add(t);
                s.assume(taken.negate());
            }
            // The checker makes the arms cover every value: no path leaves the match without taking one.
            s.become(merge(outs, base, null, null));
        }

        // ---------------------------------------------------------------- places

        /** One step from a variable to the part of it a place names. */
        private sealed interface Step {}

        private record FieldStep(int index) implements Step {}

        private record ElemStep(Linear index) implements Step {}

        /** A step into something the verifier does not follow, such as a map's value. */
        private record OtherStep() implements Step {}

        private record Place(LocalVar root, List<Step> steps, List<Type> types) {}

        /** The place an expression names, its indexes evaluated and checked; null where it is not one. */
        private Place place(Expr e, State s) {
            switch (e) {
                case Name n when n.local != null -> {
                    return new Place(n.local, new ArrayList<>(), new ArrayList<>());
                }
                case FieldAccess f when f.variant == null && f.constant == null && f.function == null -> {
                    Place p = place(f.target, s);
                    if (p == null) return null;
                    p.steps.add(new FieldStep(fieldIndex(f)));
                    p.types.add(f.type);
                    return p;
                }
                case Index ix -> {
                    Place p = place(ix.target, s);
                    if (p == null) return null;
                    Sym container = read(p, s);
                    Sym index = eval(ix.index, s);
                    if (container instanceof Sym.Seq q && index instanceof Sym.Int i && !(ix.target.type instanceof Type.MapT)) {
                        checkIndex(s, q, i.term(), ix);
                        p.steps.add(new ElemStep(i.term()));
                    } else {
                        p.steps.add(new OtherStep());
                    }
                    p.types.add(ix.type);
                    return p;
                }
                default -> {
                    return null;
                }
            }
        }

        /** The index of the field or tuple element a FieldAccess names; -1 where it names neither. */
        private static int fieldIndex(FieldAccess f) {
            if (f.fieldIndex >= 0) return f.fieldIndex;
            return f.name.matches("[0-9]{1,9}") ? Integer.parseInt(f.name) : -1;
        }

        /** A slice from..to of q, which traps (R0003) unless 0 <= from <= to <= len(q); null for an end not known as a term. */
        private void checkSlice(State s, Sym.Seq q, Linear from, Linear to, Span span, String what) {
            Formula ok = from == null || to == null ? Formula.FALSE
                : Formula.and(Formula.ge(from), Formula.le(from, to), Formula.le(to, q.len()));
            check(s, ok, span, Code.R0003, "slice `" + what + "` in bounds");
        }

        private void checkIndex(State s, Sym.Seq q, Linear i, Index ix) {
            check(s, Formula.and(Formula.ge(i), Formula.lt(i, q.len())), ix.span, Code.R0003,
                "index `" + text(ix.index.span) + "` of `" + text(ix.target.span) + "` in bounds");
        }

        private Sym read(Place p, State s) {
            Sym v = s.env.get(p.root);
            if (v == null) {
                v = fresh(p.root.type, s, null);
                s.env.put(p.root, v);
            }
            for (int i = 0; i < p.steps.size(); i++) v = stepInto(v, p.steps.get(i), p.types.get(i), s);
            return v;
        }

        private Sym stepInto(Sym v, Step step, Type t, State s) {
            if (step instanceof FieldStep f && v instanceof Sym.Rec r && f.index >= 0 && f.index < r.parts().size()) return r.parts().get(f.index);
            if (step instanceof ElemStep e && v instanceof Sym.Seq q) return element(q, e.index, s);
            return fresh(t, s, null);
        }

        private void write(Place p, Sym value, State s) {
            Sym root = s.env.get(p.root);
            if (root == null) root = fresh(p.root.type, s, null);
            s.env.put(p.root, rebuild(root, p, 0, value, s));
        }

        private Sym rebuild(Sym v, Place p, int i, Sym value, State s) {
            if (i == p.steps.size()) return value;
            Step step = p.steps.get(i);
            if (step instanceof FieldStep f && v instanceof Sym.Rec r && f.index >= 0 && f.index < r.parts().size()) {
                List<Sym> parts = new ArrayList<>(r.parts());
                parts.set(f.index, rebuild(parts.get(f.index), p, i + 1, value, s));
                return new Sym.Rec(parts);
            }
            if (step instanceof ElemStep e && v instanceof Sym.Seq q) {
                Sym inner = rebuild(element(q, e.index, s), p, i + 1, value, s);
                Sym.Seq next = new Sym.Seq(q.len(), q.cap(), nextId++, q.elem());
                memo.put("el " + next.version() + " " + e.index, inner);
                return next;
            }
            // Something the verifier does not follow changed: forget all of v but its length.
            Type t = i == 0 ? p.root.type : p.types.get(i - 1);
            if (v instanceof Sym.Seq q) return new Sym.Seq(q.len(), q.cap(), nextId++, q.elem());
            return fresh(t, s, null);
        }

        private void assign(Assign a, State s) {
            // In the order a run takes: the value first, then the place it goes to. So in xs[i] = xs[i] + 1 the read
            // on the right is checked first, as it is the one that traps, and nothing about i is assumed before it.
            Sym rhs = eval(a.value, s);
            Place p = place(a.target, s);
            if (a.op == null) {
                if (p != null) write(p, fit(rhs, a.target.type), s);
                return;
            }
            Sym old = p != null ? read(p, s) : eval(a.target, s);
            Sym v = binary(a.op, old, rhs, a.target.type, a.span, text(a.span).replaceAll(";$", ""), s);
            if (p != null) write(p, v, s);
        }

        /** Gives the place a new value about which nothing is known but its type. */
        private void havoc(Expr place, State s) {
            Place p = place(place, s);
            if (p != null) write(p, fresh(place.type, s, null), s);
        }

        // ---------------------------------------------------------------- loops

        /**
         * A number a loop may change: an integer variable, the length of a str or list variable, or such a part of a
         * struct or tuple variable, the parts named by their indexes along {@code path}.
         */
        private record Leaf(LocalVar var, List<Integer> path) {
            Linear term(Map<LocalVar, Sym> env) {
                Sym v = env.get(var);
                for (int i : path) {
                    if (!(v instanceof Sym.Rec r) || i >= r.parts().size()) return null;
                    v = r.parts().get(i);
                }
                return Run.term(v);
            }

            /** The kind of integer it is, or null for a length. */
            PrimKind kind(Map<LocalVar, Sym> env) {
                Sym v = env.get(var);
                for (int i : path) v = v instanceof Sym.Rec r && i < r.parts().size() ? r.parts().get(i) : null;
                return v instanceof Sym.Int n ? n.kind() : null;
            }
        }

        /** The leaves of variable var, whose value is v, under path: at most {@code room[0]} of them. */
        private static void leaves(LocalVar var, Sym v, List<Integer> path, List<Leaf> out, int[] room) {
            if (room[0] <= 0) return;
            if (term(v) != null) {
                out.add(new Leaf(var, List.copyOf(path)));
                room[0]--;
            } else if (v instanceof Sym.Rec r && path.size() < 3) {
                for (int i = 0; i < r.parts().size(); i++) {
                    path.add(i);
                    leaves(var, r.parts().get(i), path, out, room);
                    path.remove(path.size() - 1);
                }
            }
        }

        private static List<Leaf> leaves(List<LocalVar> changed, Map<LocalVar, Sym> env) {
            List<Leaf> out = new ArrayList<>();
            int[] room = {24};
            for (LocalVar v : changed) leaves(v, env.get(v), new ArrayList<>(), out, room);
            return out;
        }

        /**
         * An invariant to try, about leaf v: v >= base, v <= base, v >= 0, v <= base + c*k, v >= base + c*k (k the
         * iterations so far, base v's value before the loop), or v <= w.
         */
        private record Cand(int kind, Leaf v, Leaf w, Linear base, BigInteger c) {
            static final int GE_ENTRY = 0, LE_ENTRY = 1, GE_ZERO = 2, LE_STEP = 3, GE_STEP = 4, LE_VAR = 5;

            Cand(int kind, Leaf v, Leaf w, Linear base) {
                this(kind, v, w, base, BigInteger.ONE);
            }
        }

        private static Formula holds(Cand c, Map<LocalVar, Sym> env, Linear k) {
            Linear v = c.v.term(env);
            if (v == null) return Formula.FALSE;
            return switch (c.kind) {
                case Cand.GE_ENTRY -> Formula.le(c.base, v);
                case Cand.LE_ENTRY -> Formula.le(v, c.base);
                case Cand.GE_ZERO -> Formula.ge(v);
                case Cand.LE_STEP -> Formula.le(v, c.base.plus(k.times(c.c)));
                case Cand.GE_STEP -> Formula.le(c.base.plus(k.times(c.c)), v);
                default -> {
                    Linear w = c.w.term(env);
                    yield w == null ? Formula.FALSE : Formula.le(v, w);
                }
            };
        }

        private static List<Cand> candidates(List<LocalVar> changed, Map<LocalVar, Sym> env) {
            List<Cand> out = new ArrayList<>();
            List<Leaf> all = leaves(changed, env);
            for (Leaf v : all) {
                Linear t = v.term(env);
                for (int kind = Cand.GE_ENTRY; kind <= Cand.GE_ZERO; kind++) out.add(new Cand(kind, v, null, t));
                // Moves by at most one per iteration, up or down; both bounds together pin a counter: v == v0 + k.
                for (BigInteger c : List.of(BigInteger.ONE, BigInteger.ONE.negate())) {
                    out.add(new Cand(Cand.LE_STEP, v, null, t, c));
                    out.add(new Cand(Cand.GE_STEP, v, null, t, c));
                }
            }
            if (all.size() <= 8) {
                for (Leaf v : all) {
                    for (Leaf w : all) {
                        PrimKind a = v.kind(env);
                        PrimKind b = w.kind(env);
                        if (!v.equals(w) && (a == null || b == null || a == b)) out.add(new Cand(Cand.LE_VAR, v, w, null));
                    }
                }
            }
            return out;
        }

        /**
         * Invariants that bound how fast a leaf moves: where one iteration changes v by at most c (more than 1),
         * v <= v0 + c*k; by at least -c, v >= v0 - c*k. Guessed from the first pass; kept only if they prove inductive.
         */
        private List<Cand> steps(List<LocalVar> changed, Map<LocalVar, Sym> head, State edge, List<Formula> facts,
                                 Map<LocalVar, Sym> entry) {
            List<Cand> out = new ArrayList<>();
            for (Leaf v : leaves(changed, entry)) {
                Linear before = v.term(head);
                Linear after = v.term(edge.env);
                Linear base = v.term(entry);
                if (before == null || after == null || base == null) continue;
                BigInteger[] d = prover.bounds(facts, after.minus(before));
                if (d[1] != null && d[1].compareTo(BigInteger.ONE) > 0) out.add(new Cand(Cand.LE_STEP, v, null, base, d[1]));
                if (d[0] != null && d[0].compareTo(BigInteger.ONE.negate()) < 0) out.add(new Cand(Cand.GE_STEP, v, null, base, d[0]));
            }
            return out;
        }

        /** How one kind of loop starts each iteration, and what holds once it has ended. */
        private interface Iteration {
            /** Binds the loop's variables for iteration k (counted from 0) and assumes what holds then. */
            void enter(State s, Linear k);

            /** Assumes what holds after the loop has run k iterations; {@code ended}: it ended by itself, no break left it. */
            void exit(State s, Linear k, boolean ended);
        }

        private void execLoop(Loop loop, State s) {
            Iteration it = switch (loop) {
                case For f -> forIteration(f, s);
                case While w -> whileIteration(w, s);
            };
            Block body = loop instanceof For f ? f.body : ((While) loop).body;
            Set<LocalVar> mod = new LinkedHashSet<>();
            modified(loop, mod);
            List<LocalVar> changed = new ArrayList<>();
            for (LocalVar v : mod) if (s.env.containsKey(v)) changed.add(v);
            changed.sort(Comparator.comparingInt(v -> v.slot));
            List<Cand> cands = candidates(changed, s.env);
            // A guess must hold before the first iteration (k = 0), not only be kept by each: one that does not, such as
            // v >= 0 for a v that starts at -1, would contradict the others at the head, and anything follows from that.
            List<Formula> entry = s.factList();
            cands.removeIf(c -> prover.prove(entry, holds(c, s.env, Linear.ZERO)).status() != Prover.Status.PROVED);
            boolean leaves = false;
            boolean stepped = false;
            while (true) {
                State t = s.copy();
                for (LocalVar v : changed) t.env.put(v, fresh(v.type, t, null));
                Map<LocalVar, Sym> head = new LinkedHashMap<>(t.env);
                Linear k = newTerm();
                t.assume(Formula.ge(k));
                for (Cand c : cands) t.assume(holds(c, t.env, k));
                // The checks a while condition makes wait for the invariants to settle too.
                buffers.push(new ArrayList<>());
                it.enter(t, k);
                Facts base = t.facts;
                LoopCtx ctx = new LoopCtx(loop);
                loops.push(ctx);
                execBlock(body, t);
                if (!t.dead) ctx.again.add(t);
                List<Pending> pending = buffers.pop();
                loops.pop();
                List<State> edges = new ArrayList<>(ctx.again);
                edges.addAll(ctx.out);
                List<Cand> broken = new ArrayList<>();
                List<Cand> added = new ArrayList<>();
                if (!edges.isEmpty()) {
                    State e = merge(edges, base, null, null);
                    List<Formula> facts = e.factList();
                    for (Cand c : cands) {
                        if (prover.prove(facts, holds(c, e.env, k.plus(1))).status() != Prover.Status.PROVED) broken.add(c);
                    }
                    // Once the guesses so far have settled, those that hold say how far one iteration moves a variable.
                    if (broken.isEmpty() && !stepped) {
                        stepped = true;
                        added = steps(changed, head, e, facts, s.env);
                    }
                }
                if (broken.isEmpty() && added.isEmpty()) {
                    for (Pending p : pending) {
                        if (buffers.isEmpty()) prove(p);
                        else buffers.peek().add(p);
                    }
                    leaves = !ctx.out.isEmpty();
                    break;
                }
                cands.removeAll(broken);
                cands.addAll(added);
            }
            State a = s.copy();
            for (LocalVar v : changed) a.env.put(v, fresh(v.type, a, null));
            Linear k = newTerm();
            a.assume(Formula.ge(k));
            for (Cand c : cands) a.assume(holds(c, a.env, k));
            it.exit(a, k, !leaves);
            if (loop instanceof While w) a = afterLastTest(w, a, leaves);
            s.become(a);
        }

        /**
         * The state after while loop w, given {@code a}, what holds at its head and where a break leaves it: a loop that
         * ends by itself has evaluated its condition once more, which failed, and a `while let` may change variables in
         * doing so (`next(mut it)`), which the invariants, kept by each iteration, do not tell of.
         */
        private State afterLastTest(While w, State a, boolean leaves) {
            if (leaves && w.pattern == null) return a;
            Facts base = a.facts;
            State ended = a.copy();
            quiet++;
            Sym c = eval(w.cond, ended);
            if (w.pattern == null) {
                ended.assume(formula(c, ended).negate());
            } else {
                Formula matches = pattern(w.pattern, c, w.cond.type, ended);
                if (w.guard == null) ended.assume(matches.negate());
            }
            quiet--;
            return leaves ? merge(List.of(a, ended), base, null, null) : ended;
        }

        private Iteration forIteration(For f, State s) {
            if (f.isRange()) {
                Sym from = eval(f.from, s);
                Sym to = eval(f.to, s);
                Sym step = f.step == null ? null : eval(f.step, s);
                Linear lo = term(from);
                Linear hi = term(to);
                if (hi != null && f.inclusive) hi = hi.plus(1);
                Linear first = lo;
                Linear end = hi;
                BigInteger stride = f.step == null ? BigInteger.ONE
                    : step instanceof Sym.Int si && si.term().isConstant() && si.term().constant().signum() > 0 ? si.term().constant() : null;
                return new Iteration() {
                    @Override
                    public void enter(State t, Linear k) {
                        Sym.Int iv = (Sym.Int) fresh(f.var.type, t, null);
                        t.env.put(f.var, iv);
                        Linear i = iv.term();
                        if (first == null || end == null) return;
                        t.assume(Formula.le(first, i));
                        t.assume(Formula.lt(i, end));
                        // At most end - first iterations, for any step.
                        t.assume(Formula.lt(k, end.minus(first)));
                        if (stride != null && !f.rev) t.assume(Formula.eq(i, first.plus(k.times(stride))));
                        if (stride != null && f.rev && f.step == null) t.assume(Formula.eq(i, end.plus(-1).minus(k)));
                    }

                    @Override
                    public void exit(State t, Linear k, boolean ended) {
                        if (first == null || end == null) return;
                        t.assume(Formula.or(Formula.eq(k, Linear.ZERO), Formula.le(k, end.minus(first))));
                        // Counting by one, a loop that ran to its end ran once for each value of the range.
                        if (ended && stride != null && stride.equals(BigInteger.ONE)) {
                            t.assume(Formula.or(Formula.and(Formula.le(first, end), Formula.eq(k, end.minus(first))),
                                Formula.and(Formula.lt(end, first), Formula.eq(k, Linear.ZERO))));
                        }
                    }
                };
            }
            Sym source = eval(f.from, s);
            return new Iteration() {
                @Override
                public void enter(State t, Linear k) {
                    // `rev` goes from the last element to the first; the index is still the element's own.
                    Linear at = !f.rev ? k : source instanceof Sym.Seq q ? q.len().plus(-1).minus(k) : null;
                    if (f.indexVar != null) {
                        Sym ix = fresh(f.indexVar.type, t, null);
                        if (ix instanceof Sym.Int i && source instanceof Sym.Seq) t.assume(Formula.eq(i.term(), at));
                        t.env.put(f.indexVar, ix);
                    }
                    if (source instanceof Sym.Seq q && f.pieces() == null && !(f.from.type instanceof Type.MapT)
                        && !(f.from.type instanceof Type.SetT)) {
                        t.assume(Formula.lt(k, q.len()));
                        if (f.var != null) t.env.put(f.var, fit(element(q, at, t), f.var.type));
                    } else if (f.var != null) {
                        t.env.put(f.var, fresh(f.var.type, t, null));
                    }
                }

                @Override
                public void exit(State t, Linear k, boolean ended) {
                    if (source instanceof Sym.Seq q && f.pieces() == null && !(f.from.type instanceof Type.MapT)
                        && !(f.from.type instanceof Type.SetT)) {
                        t.assume(ended ? Formula.eq(k, q.len()) : Formula.le(k, q.len()));
                    }
                }
            };
        }

        private Iteration whileIteration(While w, State s) {
            Sym limit = eval(w.limit, s);
            Linear lim = term(limit);
            return new Iteration() {
                @Override
                public void enter(State t, Linear k) {
                    // The condition is evaluated also after the last iteration the limit allows; only the body is not run.
                    if (lim != null) t.assume(withinLimit(k));
                    Sym c = eval(w.cond, t);
                    if (w.pattern != null) {
                        t.assume(pattern(w.pattern, c, w.cond.type, t));
                        if (w.guard != null) t.assume(formula(eval(w.guard, t), t));
                    } else {
                        t.assume(formula(c, t));
                    }
                    if (lim != null) t.assume(Formula.lt(k, lim));
                }

                @Override
                public void exit(State t, Linear k, boolean ended) {
                    if (lim != null) t.assume(withinLimit(k));
                }

                /** At most lim iterations have run; a loop that runs none does not say its limit is 0 or more. */
                private Formula withinLimit(Linear k) {
                    return Formula.or(Formula.eq(k, Linear.ZERO), Formula.le(k, lim));
                }
            };
        }

        /** Adds to out every variable that the statement may change: assigned, passed as mut, or looped over in place. */
        private static void modified(Stmt st, Set<LocalVar> out) {
            if (st instanceof Assign a) addRoot(a.target, out);
            if (st instanceof For f && f.inPlace) addRoot(f.source(), out);
            st.forEachPart(e -> modifiedIn(e, out), b -> {
                for (Stmt x : b.stmts()) modified(x, out);
            });
        }

        private static void modifiedIn(Expr e, Set<LocalVar> out) {
            List<Arg> args = switch (e) {
                case Call c -> c.args;
                case VariantCall v -> v.args;
                case CallValue c -> c.args;
                default -> null;
            };
            if (args != null) for (Arg a : args) if (a.mut()) addRoot(a.expr(), out);
            if (e instanceof LoopExpr l) modified(l.loop, out);
            if (e instanceof Call c && c.asExpr != null) modifiedIn(c.asExpr, out);
            if (e instanceof VariantCall v && v.asCall != null) modifiedIn(v.asCall, out);
            if (e instanceof VariantCall v && v.asValueCall != null) modifiedIn(v.asValueCall, out);
            for (Expr p : e.parts()) modifiedIn(p, out);
        }

        private static void addRoot(Expr e, Set<LocalVar> out) {
            switch (e) {
                case Name n when n.local != null -> out.add(n.local);
                case FieldAccess f -> addRoot(f.target, out);
                case Index i -> addRoot(i.target, out);
                default -> { }
            }
        }

        // ---------------------------------------------------------------- patterns

        /** The condition under which {@code v} matches p; binds p's names in s. {@code v} null: nothing is known. */
        private Formula pattern(Pattern p, Sym v, Type t, State s) {
            switch (p) {
                case WildPat w -> {
                    return Formula.TRUE;
                }
                case BindPat b -> {
                    s.env.put(b.var, v != null ? fit(v, b.var.type) : fresh(b.var.type, s, null));
                    return Formula.TRUE;
                }
                case IntPat i -> {
                    return v instanceof Sym.Int n ? Formula.eq(n.term(), Linear.constant(i.value)) : freshBool(s).f();
                }
                case RangePat r -> {
                    if (!(v instanceof Sym.Int n)) return freshBool(s).f();
                    Formula upper = r.inclusive ? Formula.le(n.term(), Linear.constant(r.hi)) : Formula.lt(n.term(), Linear.constant(r.hi));
                    return Formula.and(Formula.le(Linear.constant(r.lo), n.term()), upper);
                }
                case BoolPat b -> {
                    if (!(v instanceof Sym.Bool f)) return freshBool(s).f();
                    return b.value ? f.f() : f.f().negate();
                }
                case VariantPat vp -> {
                    Variant variant = vp.variant;
                    List<Formula> parts = new ArrayList<>();
                    Sym.Enum e = v instanceof Sym.Enum x ? x : null;
                    parts.add(e != null ? Formula.eq(e.tag(), Linear.constant(variant.index)) : freshBool(s).f());
                    if (vp.args != null) {
                        for (int i = 0; i < vp.args.size(); i++) {
                            Type pt = variant.payload.get(i);
                            Sym pv = e == null ? null
                                : e.known() == variant.index && i < e.payload().size() ? e.payload().get(i)
                                : memoized("payload " + e.key() + " " + variant.index + " " + i, pt, s);
                            parts.add(pattern(vp.args.get(i), pv, pt, s));
                        }
                    }
                    return Formula.and(parts);
                }
                case TuplePat tp -> {
                    List<Formula> parts = new ArrayList<>();
                    for (int i = 0; i < tp.elems.size(); i++) {
                        Type et = t instanceof Type.TupleT tt ? tt.elems().get(i) : Type.ERROR;
                        Sym ev = v instanceof Sym.Rec r && i < r.parts().size() ? r.parts().get(i) : null;
                        parts.add(pattern(tp.elems.get(i), ev, et, s));
                    }
                    return Formula.and(parts);
                }
                case StructPat sp -> {
                    List<Formula> parts = new ArrayList<>();
                    for (int i = 0; i < sp.fields.size(); i++) {
                        int idx = sp.fieldIndexes[i];
                        Type ft = sp.decl.fields.get(idx).type;
                        Sym fv = v instanceof Sym.Rec r && idx < r.parts().size() ? r.parts().get(idx) : null;
                        parts.add(pattern(sp.fields.get(i), fv, ft, s));
                    }
                    return Formula.and(parts);
                }
                case ListPat lp -> {
                    Type et = Type.elementOf(t);
                    List<Formula> parts = new ArrayList<>();
                    Sym.Seq q = v instanceof Sym.Seq x ? x : null;
                    int named = lp.prefix.size() + lp.suffix.size();
                    if (q != null) {
                        Linear n = Linear.constant(named);
                        parts.add(lp.rest ? Formula.le(n, q.len()) : Formula.eq(q.len(), n));
                    } else {
                        parts.add(freshBool(s).f());
                    }
                    for (int i = 0; i < lp.prefix.size(); i++) {
                        Sym ev = q == null ? null : element(q, Linear.constant(i), s);
                        parts.add(pattern(lp.prefix.get(i), ev, et, s));
                    }
                    for (int j = 0; j < lp.suffix.size(); j++) {
                        Sym ev = q == null ? null : element(q, q.len().plus(j - lp.suffix.size()), s);
                        parts.add(pattern(lp.suffix.get(j), ev, et, s));
                    }
                    return Formula.and(parts);
                }
                case OrPat op -> {
                    if (!alang.ast.Ast.bindings(op).isEmpty()) {
                        for (BindPat b : alang.ast.Ast.bindings(op)) s.env.put(b.var, fresh(b.var.type, s, null));
                        return freshBool(s).f();
                    }
                    List<Formula> alts = new ArrayList<>();
                    for (Pattern a : op.alts) alts.add(pattern(a, v, t, s));
                    return Formula.or(alts);
                }
                case StrPat sp -> {
                    return freshBool(s).f();
                }
            }
        }

        // ---------------------------------------------------------------- expressions

        private Sym eval(Expr e, State s) {
            switch (e) {
                case IntLit i -> {
                    PrimKind k = Type.kind(i.type);
                    return k != null && k.isInt() ? new Sym.Int(Linear.constant(i.value), k) : new Sym.Opaque(nextId++);
                }
                case BoolLit b -> {
                    return new Sym.Bool(Formula.of(b.value));
                }
                case StrLit str -> {
                    return new Sym.Seq(Linear.constant(str.value.length), Type.capacity(str.type), nextId++, Type.U8);
                }
                case FloatLit f -> {
                    return new Sym.Opaque(nextId++);
                }
                case Name n -> {
                    if (n.local != null) {
                        Sym v = s.env.get(n.local);
                        if (v == null) {
                            v = fresh(n.local.type, s, null);
                            s.env.put(n.local, v);
                        }
                        return v;
                    }
                    if (n.constant != null) return constant(n.constant, s);
                    if (n.capacity != null) return new Sym.Int(Linear.constant(n.capacity), PrimKind.I64);
                    return new Sym.Opaque(nextId++);
                }
                case FieldAccess f -> {
                    if (f.variant != null) {
                        return new Sym.Enum(Linear.constant(f.variant.index), f.variant.index, List.of());
                    }
                    if (f.constant != null) return constant(f.constant, s);
                    if (f.function != null) return new Sym.Opaque(nextId++);
                    Sym target = eval(f.target, s);
                    int idx = fieldIndex(f);
                    if (target instanceof Sym.Rec r && idx >= 0 && idx < r.parts().size()) return r.parts().get(idx);
                    return fresh(f.type, s, null);
                }
                case Index ix -> {
                    Sym target = eval(ix.target, s);
                    Sym index = eval(ix.index, s);
                    if (ix.target.type instanceof Type.MapT) {
                        return memoized("map " + target.key() + " " + index.key(), ix.type, s);
                    }
                    if (target instanceof Sym.Seq q && index instanceof Sym.Int i) {
                        checkIndex(s, q, i.term(), ix);
                        return element(q, i.term(), s);
                    }
                    return fresh(ix.type, s, null);
                }
                case SliceExpr sl -> {
                    Sym target = eval(sl.target, s);
                    Sym from = sl.from != null ? eval(sl.from, s) : null;
                    Sym to = sl.to != null ? eval(sl.to, s) : null;
                    if (target instanceof Sym.Seq q) {
                        checkSlice(s, q, sl.from == null ? Linear.ZERO : from instanceof Sym.Int i ? i.term() : null,
                            sl.to == null ? q.len() : to instanceof Sym.Int i ? i.term() : null, sl.span, text(sl.span));
                    }
                    return fresh(sl.type, s, null);
                }
                case Call c -> {
                    return call(c, s);
                }
                case VariantCall v -> {
                    if (v.asCall != null) return eval(v.asCall, s);
                    if (v.asValueCall != null) return eval(v.asValueCall, s);
                    List<Sym> payload = new ArrayList<>();
                    for (Arg a : v.args) payload.add(eval(a.expr(), s));
                    return new Sym.Enum(Linear.constant(v.variant.index), v.variant.index, payload);
                }
                case Lambda l -> {
                    return new Sym.Opaque(nextId++);
                }
                case CallValue cv -> {
                    eval(cv.callee, s);
                    return opaqueCall(cv.args, cv.type, s);
                }
                case StructLit sl -> {
                    List<Sym> given = new ArrayList<>();
                    for (FieldInit fi : sl.fields) given.add(eval(fi.value(), s));
                    List<Sym> parts = new ArrayList<>();
                    for (int i = 0; i < sl.decl.fields.size(); i++) parts.add(fit(given.get(sl.order[i]), sl.decl.fields.get(i).type));
                    return new Sym.Rec(parts);
                }
                case Convert cv -> {
                    return convert(cv, s);
                }
                case Resize r -> {
                    Sym v = eval(r.arg, s);
                    if (v instanceof Sym.Seq q && (r.type instanceof Type.Str || r.type instanceof Type.ListT)) {
                        int cap = Type.capacity(r.type);
                        check(s, Formula.le(q.len(), Linear.constant(cap)), r.span, Code.R0004,
                            "`" + text(r.span) + "` fits in capacity " + cap);
                        return new Sym.Seq(q.len(), cap, q.version(), q.elem());
                    }
                    return fresh(r.type, s, null);
                }
                case Unary u -> {
                    return unary(u, s);
                }
                case Binary b -> {
                    if (b.op == BinOp.AND || b.op == BinOp.OR) return logic(b, s);
                    Sym l = eval(b.left, s);
                    Sym r = eval(b.right, s);
                    return binary(b.op, l, r, b.left.type, b.span, text(b.span), s);
                }
                case Try t -> {
                    return tryValue(t, s);
                }
                case TupleLit t -> {
                    List<Sym> parts = new ArrayList<>();
                    for (Expr x : t.elems) parts.add(eval(x, s));
                    return new Sym.Rec(parts);
                }
                case ArrayLit a -> {
                    List<Sym> elems = new ArrayList<>();
                    for (Expr x : a.elems) elems.add(eval(x, s));
                    if (a.type instanceof Type.ArrayT || a.type instanceof Type.ListT || a.type instanceof Type.DequeT) {
                        int cap = a.type instanceof Type.ArrayT ? -1 : Type.capacity(a.type);
                        Sym.Seq q = new Sym.Seq(Linear.constant(elems.size()), cap, nextId++, Type.elementOf(a.type));
                        for (int i = 0; i < elems.size(); i++) memo.put("el " + q.version() + " " + Linear.constant(i), elems.get(i));
                        return q;
                    }
                    return fresh(a.type, s, null);
                }
                case Repeat r -> {
                    eval(r.value, s);
                    eval(r.count, s);
                    return fresh(r.type, s, null);
                }
                case IfExpr i -> {
                    Facts base = s.facts;
                    Formula c = formula(eval(i.cond, s), s);
                    State a = s.copy();
                    a.assume(c);
                    Sym x = eval(i.then, a);
                    State b = s.copy();
                    b.assume(c.negate());
                    Sym y = eval(i.otherwise, b);
                    Sym[] out = new Sym[1];
                    s.become(merge(List.of(a, b), base, List.of(fit(x, i.type), fit(y, i.type)), out));
                    return out[0] != null ? out[0] : fresh(i.type, s, null);
                }
                case MatchExpr m -> {
                    Facts base = s.facts;
                    Sym subject = eval(m.subject, s);
                    List<State> outs = new ArrayList<>();
                    List<Sym> vals = new ArrayList<>();
                    for (ExprArm arm : m.arms) {
                        State t = s.copy();
                        Formula f = pattern(arm.pattern(), subject, m.subject.type, t);
                        t.assume(f);
                        Formula taken = f;
                        if (arm.guard() != null) {
                            Formula g = formula(eval(arm.guard(), t), t);
                            t.assume(g);
                            taken = Formula.and(f, g);
                        }
                        vals.add(fit(eval(arm.value(), t), m.type));
                        outs.add(t);
                        s.assume(taken.negate());
                    }
                    Sym[] out = new Sym[1];
                    s.become(merge(outs, base, vals, out));
                    return out[0] != null ? out[0] : fresh(m.type, s, null);
                }
                case LoopExpr l -> {
                    execLoop(l.loop, s);
                    State after = s.copy();
                    eval(l.otherwise, after);
                    return fresh(l.type, s, null);
                }
            }
        }

        /** The value of a constant: its integer or bool, or a value of its type that every read shares. */
        private Sym constant(ConstDecl c, State s) {
            PrimKind k = Type.kind(c.type);
            if (k != null && k.isInt() && c.value instanceof Long l) {
                BigInteger v = k == PrimKind.U64 ? new BigInteger(Long.toUnsignedString(l)) : BigInteger.valueOf(l);
                return new Sym.Int(Linear.constant(v), k);
            }
            if (k != null && k.isInt() && c.value instanceof BigInteger b) return new Sym.Int(Linear.constant(b), k);
            if (c.value instanceof Boolean b) return new Sym.Bool(Formula.of(b));
            return memoized("const " + idOf(c), c.type, s);
        }

        private Sym logic(Binary b, State s) {
            Formula l = formula(eval(b.left, s), s);
            Formula cond = b.op == BinOp.AND ? l : l.negate();
            State t = s.copy();
            t.assume(cond);
            Facts base = t.facts;
            Formula r = formula(eval(b.right, t), t);
            // What evaluating the right operand added holds only where it was evaluated.
            s.assume(Formula.implies(cond, Formula.and(since(t.facts, base))));
            return new Sym.Bool(b.op == BinOp.AND ? Formula.and(l, r) : Formula.or(l, r));
        }

        private Sym unary(Unary u, State s) {
            Sym v = eval(u.operand, s);
            switch (u.op) {
                case NOT -> {
                    return new Sym.Bool(formula(v, s).negate());
                }
                case NEG -> {
                    if (!(v instanceof Sym.Int i)) return fresh(u.type, s, null);
                    Linear r = i.term().negate();
                    checkRange(s, r, i.kind(), u.span, Code.R0001, "`" + text(u.span) + "` fits in " + i.kind().name);
                    return new Sym.Int(r, i.kind());
                }
                default -> {
                    if (!(v instanceof Sym.Int i)) return fresh(u.type, s, null);
                    // ~x is -x - 1 in two's complement, and max - x for an unsigned x.
                    Linear r = i.kind().signed ? i.term().negate().plus(-1) : Linear.constant(i.kind().max()).minus(i.term());
                    return new Sym.Int(r, i.kind());
                }
            }
        }

        /** {@code l op r} for operands of type t (or a compound assignment's), with its checks. */
        private Sym binary(BinOp op, Sym l, Sym r, Type t, Span span, String txt, State s) {
            PrimKind k = Type.kind(t);
            if (op.isEquality() || op.isOrdering()) return compare(op, l, r, t, s);
            if (!(l instanceof Sym.Int a) || k == null || !k.isInt()) {
                if (op == BinOp.DIV || op == BinOp.MOD) {
                    if (r instanceof Sym.Int z && k != null && k.isInt()) nonZero(s, z.term(), span, txt);
                }
                return fresh(t, s, null);
            }
            Sym.Int b = r instanceof Sym.Int x ? x : null;
            String fits = "`" + txt + "` fits in " + k.name;
            switch (op) {
                case ADD, SUB -> {
                    if (b == null) return fresh(t, s, null);
                    Linear res = op == BinOp.ADD ? a.term().plus(b.term()) : a.term().minus(b.term());
                    checkRange(s, res, k, span, Code.R0001, fits);
                    return new Sym.Int(res, k);
                }
                case MUL -> {
                    if (b == null) return fresh(t, s, null);
                    Linear res = multiply(a.term(), b.term(), s);
                    checkRange(s, res, k, span, Code.R0001, fits);
                    return new Sym.Int(res, k);
                }
                case DIV -> {
                    if (b == null) return fresh(t, s, null);
                    nonZero(s, b.term(), span, txt);
                    if (k.signed) {
                        Formula minByMinusOne = Formula.and(Formula.eq(a.term(), Linear.constant(k.min())), Formula.eq(b.term(), Linear.constant(-1)));
                        check(s, minByMinusOne.negate(), span, Code.R0001, fits);
                    }
                    return new Sym.Int(quotient(a.term(), b.term(), k, s), k);
                }
                case MOD -> {
                    if (b == null) return fresh(t, s, null);
                    nonZero(s, b.term(), span, txt);
                    return new Sym.Int(remainder(a.term(), b.term(), k, s), k);
                }
                case SHL, SHR -> {
                    if (b != null) {
                        check(s, Formula.between(b.term(), BigInteger.ZERO, BigInteger.valueOf(k.bits - 1)), span, Code.R0012,
                            "shift amount of `" + txt + "` in 0.." + (k.bits - 1));
                    }
                    Sym.Int res = (Sym.Int) fresh(t, s, null);
                    if (op == BinOp.SHR && b != null && b.term().isConstant() && b.term().constant().signum() >= 0
                        && b.term().constant().intValue() < k.bits) {
                        // x >> n rounds x / 2^n down, for either sign.
                        BigInteger p = BigInteger.ONE.shiftLeft(b.term().constant().intValue());
                        Linear scaled = res.term().times(p);
                        s.assume(Formula.and(Formula.le(scaled, a.term()), Formula.le(a.term(), scaled.plus(p.subtract(BigInteger.ONE)))));
                    }
                    if (op == BinOp.SHL && b != null && b.term().isConstant() && b.term().constant().signum() >= 0
                        && b.term().constant().intValue() < k.bits) {
                        // x << n is x * 2^n where that fits the type: no bit is lost.
                        Linear exact = a.term().times(BigInteger.ONE.shiftLeft(b.term().constant().intValue()));
                        Formula lossless = Formula.between(exact, k.min(), k.max());
                        s.assume(Formula.implies(lossless, Formula.eq(res.term(), exact)));
                    } else if (op == BinOp.SHL && !k.signed && a.term().equals(Linear.ONE)) {
                        // 1 << n, n in range, is 2^n: one bit set.
                        s.assume(Formula.between(res.term(), BigInteger.ONE, BigInteger.ONE.shiftLeft(k.bits - 1)));
                    }
                    return res;
                }
                default -> {
                    // & | ^: a value of the type; x & m, for m >= 0, lies in 0..m.
                    Sym.Int res = (Sym.Int) fresh(t, s, null);
                    if (op == BinOp.BAND) {
                        for (Sym.Int m : b == null ? List.of(a) : List.of(a, b)) {
                            if (m.term().isConstant() && m.term().constant().signum() >= 0) {
                                s.assume(Formula.between(res.term(), BigInteger.ZERO, m.term().constant()));
                            }
                        }
                        if (!k.signed && b != null) {
                            s.assume(Formula.le(res.term(), a.term()));
                            s.assume(Formula.le(res.term(), b.term()));
                        }
                    }
                    return res;
                }
            }
        }

        private void nonZero(State s, Linear d, Span span, String txt) {
            check(s, Formula.ne(d, Linear.ZERO), span, Code.R0002, "divisor of `" + txt + "` is not 0");
        }

        /**
         * a * b: exact where either is a constant; otherwise a new value within the products of the two operands'
         * bounds, as the prover finds them on this path.
         */
        private Linear multiply(Linear a, Linear b, State s) {
            if (a.isConstant()) return b.times(a.constant());
            if (b.isConstant()) return a.times(b.constant());
            Linear p = newTerm();
            List<Formula> facts = s.factList();
            BigInteger[] ba = prover.bounds(facts, a);
            BigInteger[] bb = a.equals(b) ? ba : prover.bounds(facts, b);
            if (ba[0] != null && ba[1] != null && bb[0] != null && bb[1] != null) {
                List<BigInteger> corners = List.of(ba[0].multiply(bb[0]), ba[0].multiply(bb[1]), ba[1].multiply(bb[0]), ba[1].multiply(bb[1]));
                BigInteger lo = Collections.min(corners);
                BigInteger hi = Collections.max(corners);
                if (a.equals(b)) lo = lo.max(BigInteger.ZERO);
                s.assume(Formula.between(p, lo, hi));
            } else if (a.equals(b)) {
                s.assume(Formula.ge(p));
            }
            return p;
        }

        /** a / b, rounded toward zero, b not 0. */
        private Linear quotient(Linear a, Linear b, PrimKind k, State s) {
            Linear q = newTerm();
            if (b.isConstant()) {
                BigInteger c = b.constant();
                BigInteger m = c.abs();
                // a = m * q' + r with r of a's sign and |r| < m; q = q' for c > 0, -q' for c < 0.
                Linear qq = c.signum() > 0 ? q : q.negate();
                Linear r = a.minus(qq.times(m));
                s.assume(Formula.or(
                    Formula.and(Formula.ge(a), Formula.ge(r), Formula.le(r, Linear.constant(m.subtract(BigInteger.ONE)))),
                    Formula.and(Formula.lt(a, Linear.ZERO), Formula.le(r, Linear.ZERO), Formula.le(Linear.constant(m.subtract(BigInteger.ONE).negate()), r))));
                return q;
            }
            s.assume(Formula.between(q, k.min(), k.max()));
            // b = 1 or -1 gives a or -a; any other b at most half of a in size, with the sign of a / b.
            Linear two = Linear.constant(2);
            Linear q2 = q.times(BigInteger.TWO);
            s.assume(Formula.or(
                Formula.and(Formula.eq(b, Linear.ONE), Formula.eq(q, a)),
                Formula.and(Formula.eq(b, Linear.constant(-1)), Formula.eq(q, a.negate())),
                Formula.and(Formula.le(two, b), Formula.ge(a), Formula.ge(q2), Formula.le(q2, a)),
                Formula.and(Formula.le(two, b), Formula.lt(a, Linear.ZERO), Formula.le(q2, Linear.ZERO), Formula.le(a, q2)),
                Formula.and(Formula.le(b, two.negate()), Formula.ge(a), Formula.le(q2, Linear.ZERO), Formula.le(a.negate(), q2)),
                Formula.and(Formula.le(b, two.negate()), Formula.lt(a, Linear.ZERO), Formula.ge(q2), Formula.le(q2, a.negate()))));
            ratioBounds(a, b, q, s);
            return q;
        }

        /** The largest ratio {@link #ratioBounds} looks for. */
        private static final long MAX_RATIO = 1L << 20;

        /**
         * For a divisor b that is positive on this path: the least constant k for which this path implies a <= k * b, and
         * the greatest for which it implies a >= k * b, bound q = a / b to k from above and below. Rounding toward zero
         * keeps both: a / b <= k gives q <= k, and a / b >= k gives q >= k. This is what proves `part * 100 / whole <=
         * 100` from `part <= whole`, which the size bounds of {@link #quotient} cannot.
         */
        private void ratioBounds(Linear a, Linear b, Linear q, State s) {
            List<Formula> facts = s.factList();
            if (prover.prove(facts, Formula.le(Linear.ONE, b)).status() != Prover.Status.PROVED) return;
            // a <= k * b holds for every k above the least, as b > 0: search for the least by halving.
            Long upper = least(k -> prover.prove(facts, Formula.le(a, b.times(BigInteger.valueOf(k)))).status() == Prover.Status.PROVED);
            if (upper != null) s.assume(Formula.le(q, Linear.constant(BigInteger.valueOf(upper))));
            Long lower = least(k -> prover.prove(facts, Formula.le(b.times(BigInteger.valueOf(-k)), a)).status() == Prover.Status.PROVED);
            if (lower != null) s.assume(Formula.le(Linear.constant(BigInteger.valueOf(-lower)), q));
        }

        /** The least k in -MAX_RATIO..MAX_RATIO for which {@code p}, true of every k above one, holds; null if none. */
        private static Long least(java.util.function.LongPredicate p) {
            long lo = -MAX_RATIO;
            long hi = MAX_RATIO;
            if (!p.test(hi)) return null;
            if (p.test(lo)) return lo;
            while (hi - lo > 1) {
                long mid = lo + (hi - lo) / 2;
                if (p.test(mid)) hi = mid;
                else lo = mid;
            }
            return hi;
        }

        /** a % b, of a's sign and smaller than b in size, b not 0. */
        private Linear remainder(Linear a, Linear b, PrimKind k, State s) {
            Linear r = newTerm();
            if (b.isConstant()) {
                BigInteger m = b.constant().abs();
                Linear q = newTerm();
                s.assume(Formula.eq(a, q.times(m).plus(r)));
                s.assume(Formula.or(
                    Formula.and(Formula.ge(a), Formula.ge(r), Formula.le(r, Linear.constant(m.subtract(BigInteger.ONE)))),
                    Formula.and(Formula.lt(a, Linear.ZERO), Formula.le(r, Linear.ZERO), Formula.le(Linear.constant(m.subtract(BigInteger.ONE).negate()), r))));
                return r;
            }
            s.assume(Formula.between(r, k.min(), k.max()));
            s.assume(Formula.or(Formula.and(Formula.ge(a), Formula.ge(r), Formula.le(r, a)),
                Formula.and(Formula.le(a, Linear.ZERO), Formula.le(r, Linear.ZERO), Formula.le(a, r))));
            s.assume(Formula.or(Formula.and(Formula.lt(Linear.ZERO, b), Formula.lt(r, b), Formula.lt(b.negate(), r)),
                Formula.and(Formula.lt(b, Linear.ZERO), Formula.lt(r, b.negate()), Formula.lt(b, r))));
            return r;
        }

        private Sym compare(BinOp op, Sym l, Sym r, Type t, State s) {
            if (l instanceof Sym.Int a && r instanceof Sym.Int b) {
                Linear x = a.term();
                Linear y = b.term();
                return new Sym.Bool(switch (op) {
                    case EQ -> Formula.eq(x, y);
                    case NE -> Formula.ne(x, y);
                    case LT -> Formula.lt(x, y);
                    case LE -> Formula.le(x, y);
                    case GT -> Formula.lt(y, x);
                    default -> Formula.le(y, x);
                });
            }
            if (l instanceof Sym.Bool a && r instanceof Sym.Bool b && op.isEquality()) {
                Formula f = Formula.iff(a.f(), b.f());
                return new Sym.Bool(op == BinOp.EQ ? f : f.negate());
            }
            boolean unitEnum = t instanceof Type.EnumT et && et.decl().variants.stream().allMatch(v -> v.payload.isEmpty());
            if (l instanceof Sym.Enum a && r instanceof Sym.Enum b && op.isEquality() && unitEnum) {
                Formula f = Formula.eq(a.tag(), b.tag());
                return new Sym.Bool(op == BinOp.EQ ? f : f.negate());
            }
            Sym.Bool f = freshBool(s);
            Formula same = f.f();
            if (op == BinOp.NE) same = same.negate();
            if (l instanceof Sym.Seq a && r instanceof Sym.Seq b && op.isEquality()) {
                // Equal strs and lists are of equal length.
                s.assume(Formula.implies(same, Formula.eq(a.len(), b.len())));
            }
            if (l instanceof Sym.Enum a && r instanceof Sym.Enum b && op.isEquality()) {
                // Equal enum values are of the same variant.
                s.assume(Formula.implies(same, Formula.eq(a.tag(), b.tag())));
            }
            return f;
        }

        private Sym convert(Convert cv, State s) {
            Sym v = eval(cv.arg, s);
            PrimKind to = cv.target;
            if (!to.isInt()) return fresh(cv.type, s, null);
            if (v instanceof Sym.Int i) {
                if (!(i.kind().min().compareTo(to.min()) >= 0 && i.kind().max().compareTo(to.max()) <= 0)) {
                    checkRange(s, i.term(), to, cv.span, Code.R0009, "`" + text(cv.span) + "`: the value fits in " + to.name);
                }
                return new Sym.Int(i.term(), to);
            }
            if (v instanceof Sym.Bool b) {
                Linear x = newTerm();
                s.assume(Formula.between(x, BigInteger.ZERO, BigInteger.ONE));
                s.assume(Formula.iff(Formula.ge(x.plus(-1)), b.f()));
                return new Sym.Int(x, to);
            }
            return fresh(cv.type, s, null);
        }

        private Sym tryValue(Try t, State s) {
            Sym v = eval(t.inner, s);
            if (!(t.inner.type instanceof Type.EnumT et)) return fresh(t.type, s, null);
            EnumDecl decl = et.decl();
            int ok = -1;
            for (Variant x : decl.variants) if (x.name.equals("Some") || x.name.equals("Ok")) ok = x.index;
            if (ok < 0 || !(v instanceof Sym.Enum e)) return fresh(t.type, s, null);
            if (e.known() == ok && !e.payload().isEmpty()) return e.payload().get(0);
            Formula isOk = Formula.eq(e.tag(), Linear.constant(ok));
            State fail = s.copy();
            fail.assume(isOk.negate());
            Sym failed = t.ret != null ? fresh(t.ret, fail, null) : null;
            if (failed instanceof Sym.Enum fe && t.ret instanceof Type.EnumT rt) {
                for (Variant x : rt.decl().variants) {
                    if (x.name.equals("Some") || x.name.equals("Ok")) fail.assume(Formula.ne(fe.tag(), Linear.constant(x.index)));
                }
            }
            checkEnsures(fail, failed, t.span);
            s.assume(isOk);
            Type payloadType = decl.variants.get(ok).payload.isEmpty() ? t.type : decl.variants.get(ok).payload.get(0);
            if (e.known() == ok) return fresh(payloadType, s, null);
            return memoized("payload " + e.key() + " " + ok + " 0", payloadType, s);
        }

        // ---------------------------------------------------------------- calls

        private Sym call(Call c, State s) {
            if (c.asExpr != null) return eval(c.asExpr, s);
            if (c.builtin != null) return builtin(c, s);
            if (c.fn != null && c.fnParam == null) return callUser(c, c.fn, s);
            return opaqueCall(c.args, c.type, s);
        }

        /** A call the verifier does not follow: its arguments evaluated, its mut arguments forgotten. */
        private Sym opaqueCall(List<Arg> args, Type ret, State s) {
            for (Arg a : args) if (!a.mut()) eval(a.expr(), s);
            for (Arg a : args) if (a.mut()) havoc(a.expr(), s);
            return ret instanceof Type.Void ? null : fresh(ret, s, null);
        }

        private Sym callUser(Call c, FnDecl f, State s) {
            List<Sym> args = new ArrayList<>();
            List<Place> places = new ArrayList<>();
            for (Arg a : c.args) {
                if (a.mut()) {
                    Place p = place(a.expr(), s);
                    places.add(p);
                    args.add(p != null ? read(p, s) : eval(a.expr(), s));
                } else {
                    places.add(null);
                    args.add(eval(a.expr(), s));
                }
            }
            Map<LocalVar, Sym> callee = new LinkedHashMap<>();
            for (int i = 0; i < f.paramVars.size() && i < args.size(); i++) callee.put(f.paramVars.get(i), fit(args.get(i), f.paramVars.get(i).type));
            for (Expr r : f.requires) {
                Formula g = inCallee(callee, s, () -> formula(eval(r, s), s));
                check(s, g, c.span, Code.R0006, "`" + f.name + "(...)` meets `requires " + text(r.span) + "`");
            }
            Sym result = null;
            if (!(f.ret instanceof Type.Void)) {
                if (pure(f) && !c.hasMutArg()) {
                    StringBuilder key = new StringBuilder("call ").append(idOf(f));
                    for (Sym a : args) key.append(' ').append(a.key());
                    result = memoized(key.toString(), f.ret, s);
                } else {
                    result = fresh(f.ret, s, null);
                }
            }
            for (int i = 0; i < places.size(); i++) {
                if (places.get(i) == null) continue;
                Sym after = fresh(c.args.get(i).expr().type, s, null);
                write(places.get(i), after, s);
                if (i < f.paramVars.size()) callee.put(f.paramVars.get(i), after);
            }
            if (f.resultVar != null && result != null) callee.put(f.resultVar, fit(result, f.ret));
            for (Expr x : f.ensures) s.assume(inCallee(callee, s, () -> formula(eval(x, s), s)));
            Expr body = inlinable(f);
            if (body != null && places.stream().allMatch(Objects::isNull) && (result instanceof Sym.Int || result instanceof Sym.Bool)) {
                // The call ran the one expression on this path, so what it is follows, as does each check it passed.
                Sym value = result;
                s.assume(inCallee(callee, s, () -> switch (value) {
                    case Sym.Int i when eval(body, s) instanceof Sym.Int v -> Formula.eq(i.term(), v.term());
                    case Sym.Bool b -> Formula.iff(b.f(), formula(eval(body, s), s));
                    default -> Formula.TRUE;
                }));
            }
            return result;
        }

        /** Evaluates a callee's contract with its parameters bound, its own checks left to the callee. */
        private Formula inCallee(Map<LocalVar, Sym> env, State s, java.util.function.Supplier<Formula> f) {
            Map<LocalVar, Sym> saved = s.env;
            s.env = new LinkedHashMap<>(env);
            quiet++;
            try {
                return f.get();
            } finally {
                quiet--;
                s.env = saved;
            }
        }

        /** Whether every call of f with the same arguments gives the same result: it reaches no host fn. */
        private static boolean pure(FnDecl f) {
            Set<FnDecl> seen = new HashSet<>();
            Deque<FnDecl> work = new ArrayDeque<>(List.of(f));
            while (!work.isEmpty()) {
                FnDecl g = work.pop();
                if (!seen.add(g)) continue;
                if (g.host || !g.dynamicCalls.isEmpty() || !g.fnValues.isEmpty()) return false;
                work.addAll(g.callees);
            }
            return true;
        }

        private Sym builtin(Call c, State s) {
            Builtin b = c.builtin;
            switch (b) {
                case PUSH, PUSH_FRONT, POP, POP_FRONT, CLEAR -> {
                    Arg target = c.args.get(0);
                    for (Arg a : c.args.subList(1, c.args.size())) eval(a.expr(), s);
                    Place p = place(target.expr(), s);
                    Sym v = p != null ? read(p, s) : eval(target.expr(), s);
                    if (!(v instanceof Sym.Seq q) || q.cap() < 0 || p == null) return opaqueCall(List.of(target), c.type, s);
                    String name = text(target.expr().span);
                    Linear len = q.len();
                    if (b == Builtin.PUSH || b == Builtin.PUSH_FRONT) {
                        check(s, Formula.lt(len, Linear.constant(q.cap())), c.span, Code.R0004,
                            "`" + name + "` has room for " + b.name);
                        write(p, new Sym.Seq(len.plus(1), q.cap(), nextId++, q.elem()), s);
                        return null;
                    }
                    if (b == Builtin.POP || b == Builtin.POP_FRONT) {
                        check(s, Formula.lt(Linear.ZERO, len), c.span, Code.R0012, "`" + name + "` is not empty for " + b.name);
                        Sym taken = element(q, b == Builtin.POP ? len.plus(-1) : Linear.ZERO, s);
                        write(p, new Sym.Seq(len.plus(-1), q.cap(), nextId++, q.elem()), s);
                        return taken;
                    }
                    write(p, new Sym.Seq(Linear.ZERO, q.cap(), nextId++, q.elem()), s);
                    return null;
                }
                default -> { }
            }
            List<Sym> args = new ArrayList<>();
            for (Arg a : c.args) if (!a.mut()) args.add(eval(a.expr(), s));
            for (Arg a : c.args) if (a.mut()) havoc(a.expr(), s);
            if (c.type instanceof Type.Void && b != Builtin.ASSERT_EQ) return null;
            Sym.Int x = args.size() > 0 && args.get(0) instanceof Sym.Int i ? i : null;
            Sym.Int y = args.size() > 1 && args.get(1) instanceof Sym.Int i ? i : null;
            PrimKind k = Type.kind(c.type);
            switch (b) {
                case ASSERT_EQ -> {
                    if (args.size() == 2) {
                        Sym eq = compare(BinOp.EQ, args.get(0), args.get(1), c.args.get(0).expr().type, s);
                        check(s, formula(eq, s), c.span, Code.R0005, "assert_eq " + text(c.span));
                    }
                    return null;
                }
                case LEN -> {
                    if (args.get(0) instanceof Sym.Seq q) return new Sym.Int(q.len(), PrimKind.I64);
                }
                case SLICE -> {
                    if (args.get(0) instanceof Sym.Seq q) {
                        checkSlice(s, q, y == null ? null : y.term(), args.get(2) instanceof Sym.Int z ? z.term() : null, c.span,
                            text(c.span));
                    }
                }
                case ALL -> {
                    if (c.fnArg != null && c.fnArgLocal == null && args.get(0) instanceof Sym.Seq q && applicable(c.fnArg)) {
                        return all(c.fnArg, q, s);
                    }
                }
                case CAP -> {
                    if (args.get(0) instanceof Sym.Seq q && q.cap() >= 0) return new Sym.Int(Linear.constant(q.cap()), PrimKind.I64);
                }
                case MIN, MAX -> {
                    if (x != null && y != null && args.size() == 2) {
                        Linear m = newTerm();
                        Formula xFirst = b == Builtin.MIN ? Formula.le(x.term(), y.term()) : Formula.le(y.term(), x.term());
                        s.assume(Formula.or(Formula.and(xFirst, Formula.eq(m, x.term())), Formula.and(xFirst.negate(), Formula.eq(m, y.term()))));
                        return new Sym.Int(m, x.kind());
                    }
                }
                case ABS -> {
                    if (x != null && x.kind().signed) {
                        Linear m = newTerm();
                        checkRange(s, x.term().negate(), x.kind(), c.span, Code.R0001, "`" + text(c.span) + "` fits in " + x.kind().name);
                        s.assume(Formula.or(Formula.and(Formula.ge(x.term()), Formula.eq(m, x.term())),
                            Formula.and(Formula.lt(x.term(), Linear.ZERO), Formula.eq(m, x.term().negate()))));
                        return new Sym.Int(m, x.kind());
                    }
                }
                case ABS_DIFF -> {
                    if (x != null && y != null) {
                        Linear d = x.term().minus(y.term());
                        Linear m = newTerm();
                        s.assume(Formula.or(Formula.and(Formula.ge(d), Formula.eq(m, d)), Formula.and(Formula.lt(d, Linear.ZERO), Formula.eq(m, d.negate()))));
                        if (x.kind().signed) {
                            checkRange(s, m, x.kind(), c.span, Code.R0001, "`" + text(c.span) + "` fits in " + x.kind().name);
                        }
                        return new Sym.Int(m, x.kind());
                    }
                }
                case CLAMP -> {
                    if (x != null && y != null && args.get(2) instanceof Sym.Int z) {
                        // clamp traps unless lo <= hi: once it has returned, lo <= hi.
                        s.assume(Formula.le(y.term(), z.term()));
                        Linear m = newTerm();
                        s.assume(Formula.or(
                            Formula.and(Formula.lt(x.term(), y.term()), Formula.eq(m, y.term())),
                            Formula.and(Formula.lt(z.term(), x.term()), Formula.eq(m, z.term())),
                            Formula.and(Formula.le(y.term(), x.term()), Formula.le(x.term(), z.term()), Formula.eq(m, x.term()))));
                        return new Sym.Int(m, x.kind());
                    }
                }
                case SATURATING_ADD, SATURATING_SUB -> {
                    if (x != null && y != null && k != null) {
                        Linear exact = b == Builtin.SATURATING_ADD ? x.term().plus(y.term()) : x.term().minus(y.term());
                        Linear m = newTerm();
                        Linear lo = Linear.constant(k.min());
                        Linear hi = Linear.constant(k.max());
                        s.assume(Formula.or(
                            Formula.and(Formula.lt(exact, lo), Formula.eq(m, lo)),
                            Formula.and(Formula.lt(hi, exact), Formula.eq(m, hi)),
                            Formula.and(Formula.le(lo, exact), Formula.le(exact, hi), Formula.eq(m, exact))));
                        return new Sym.Int(m, k);
                    }
                }
                case IS_DIGIT, IS_ALPHA, IS_ALNUM, IS_UPPER, IS_LOWER, IS_HEX_DIGIT -> {
                    if (x != null && x.kind() == PrimKind.U8) {
                        Linear ch = x.term();
                        Formula digit = Formula.between(ch, BigInteger.valueOf('0'), BigInteger.valueOf('9'));
                        Formula upper = Formula.between(ch, BigInteger.valueOf('A'), BigInteger.valueOf('Z'));
                        Formula lower = Formula.between(ch, BigInteger.valueOf('a'), BigInteger.valueOf('z'));
                        return new Sym.Bool(switch (b) {
                            case IS_DIGIT -> digit;
                            case IS_ALPHA -> Formula.or(upper, lower);
                            case IS_ALNUM -> Formula.or(digit, upper, lower);
                            case IS_UPPER -> upper;
                            case IS_LOWER -> lower;
                            default -> Formula.or(digit, Formula.between(ch, BigInteger.valueOf('a'), BigInteger.valueOf('f')),
                                Formula.between(ch, BigInteger.valueOf('A'), BigInteger.valueOf('F')));
                        });
                    }
                }
                case IS_SOME, IS_NONE, IS_OK, IS_ERR -> {
                    if (args.get(0) instanceof Sym.Enum e && c.args.get(0).expr().type instanceof Type.EnumT et) {
                        String name = switch (b) {
                            case IS_SOME -> "Some";
                            case IS_NONE -> "None";
                            case IS_OK -> "Ok";
                            default -> "Err";
                        };
                        for (Variant v : et.decl().variants) {
                            if (v.name.equals(name)) return new Sym.Bool(Formula.eq(e.tag(), Linear.constant(v.index)));
                        }
                    }
                }
                case UNWRAP_OR -> {
                    if (args.get(0) instanceof Sym.Enum e && args.size() == 2 && args.get(1) instanceof Sym.Int d
                        && c.args.get(0).expr().type instanceof Type.EnumT et) {
                        int ok = -1;
                        for (Variant v : et.decl().variants) if (v.name.equals("Some") || v.name.equals("Ok")) ok = v.index;
                        if (ok >= 0 && !et.decl().variants.get(ok).payload.isEmpty()) {
                            Type pt = et.decl().variants.get(ok).payload.get(0);
                            // The same payload as a match on the value binds.
                            Sym p = e.known() == ok && !e.payload().isEmpty() ? e.payload().get(0)
                                : memoized("payload " + e.key() + " " + ok + " 0", pt, s);
                            if (p instanceof Sym.Int pi) {
                                Linear m = newTerm();
                                Formula isOk = Formula.eq(e.tag(), Linear.constant(ok));
                                s.assume(Formula.or(Formula.and(isOk, Formula.eq(m, pi.term())),
                                    Formula.and(isOk.negate(), Formula.eq(m, d.term()))));
                                return new Sym.Int(m, d.kind());
                            }
                        }
                    }
                }
                default -> { }
            }
            if (b.pure && !c.hasMutArg() && !(c.type instanceof Type.Void)) {
                StringBuilder key = new StringBuilder("builtin ").append(b.name).append(' ').append(c.type);
                for (Sym a : args) key.append(' ').append(a.key());
                return memoized(key.toString(), c.type, s);
            }
            return fresh(c.type, s, null);
        }
    }
}
