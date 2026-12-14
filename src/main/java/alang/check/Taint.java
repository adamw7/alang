package alang.check;

import alang.ast.Ast.*;
import alang.ast.Builtin;
import alang.diag.Code;
import alang.diag.Diagnostics;
import alang.diag.Span;
import alang.types.Type;
import java.util.*;

/**
 * Where untrusted data goes (SPEC §10.3): the reply of a host fn declared {@code -> untrusted T}, which someone other
 * than the tool's caller wrote (a web page, an email, a file a stranger uploaded), must not reach a host fn's parameter
 * unless that parameter is declared {@code untrusted} too (E0803). Otherwise text that a third party wrote could pick the
 * address an email goes to, the URL fetched next or the row deleted: a prompt injection that acts without a model.
 *
 * <p>The analysis is static, and follows data, not control. A value is untrusted if it is computed from an untrusted one:
 * by an operator, a builtin, a field, an element, a slice, a conversion, a pattern that binds part of it, or a function
 * of the program whose result depends on it. Which branch of an `if` or arm of a `match` runs is not data: mapping
 * outside text to one of the program's own values, {@code match trim(page) { "yes" => Answer.Yes, _ => Answer.No }},
 * is how a program checks it. {@code trust(x)} vouches for a value where that is intended.
 *
 * <p>Each function is analysed once, for every caller: its {@link Summary} says which of its parameters its result and
 * its `mut` parameters may hold, which untrusted replies they may hold whatever the arguments, and which parameters
 * reach a host fn's parameter that takes no untrusted data. A program has no recursion, so the summaries of the
 * functions a function calls are always computed before its own.
 */
final class Taint {
    /**
     * The call of a host fn whose reply is untrusted: where an untrusted value comes from, and the source its reply is
     * from, `untrusted<web>` ("" when it names none).
     */
    record Origin(String host, Span call, String source) {}

    /**
     * What a value may hold: untrusted replies ({@code origins}, the first one found from each source) and, within the
     * function being analysed, the values of its parameters ({@code params}, by index).
     */
    record Label(SortedMap<String, Origin> origins, Set<Integer> params) {
        static final Label CLEAN = new Label(Collections.emptySortedMap(), Set.of());

        static Label param(int i) {
            return new Label(Collections.emptySortedMap(), Set.of(i));
        }

        static Label from(Origin o) {
            return new Label(Collections.unmodifiableSortedMap(new TreeMap<>(Map.of(o.source, o))), Set.of());
        }

        boolean clean() {
            return origins.isEmpty() && params.isEmpty();
        }

        /** The first untrusted reply it may hold, of the source first in order; null for none. */
        Origin origin() {
            return origins.isEmpty() ? null : origins.get(origins.firstKey());
        }

        Label join(Label o) {
            if (o == null || o.clean() || o.equals(this)) return this;
            if (clean()) return o;
            Set<Integer> ps = params;
            if (!params.containsAll(o.params)) {
                ps = new TreeSet<>(params);
                ps.addAll(o.params);
                ps = Collections.unmodifiableSet(ps);
            }
            SortedMap<String, Origin> os = origins;
            if (!origins.keySet().containsAll(o.origins.keySet())) {
                TreeMap<String, Origin> m = new TreeMap<>(origins);
                o.origins.forEach(m::putIfAbsent);
                os = Collections.unmodifiableSortedMap(m);
            }
            return new Label(os, ps);
        }

        /** Only the untrusted replies: what a value of a callee holds whatever its arguments. */
        Label originOnly() {
            return origins.isEmpty() ? CLEAN : new Label(origins, Set.of());
        }
    }

    /**
     * A host fn's parameter that takes no untrusted data, or only that of the sources {@code accepts} names
     * (`untrusted<web>`), and the functions of the program that pass a value on to it, from the outermost: {@code via}
     * is empty for the host fn's own call.
     */
    record Sink(String host, String param, List<String> via, Set<String> accepts) {
        Sink through(String fn) {
            List<String> v = new ArrayList<>();
            v.add(fn);
            v.addAll(via);
            return new Sink(host, param, List.copyOf(v), accepts);
        }
    }

    /** What a call of a function does with untrusted data, in terms of its parameters. */
    static final class Summary {
        Label result = Label.CLEAN;
        /** For each `mut` parameter, what it may hold when the function returns. */
        final Map<Integer, Label> mutOut = new TreeMap<>();
        /**
         * For each parameter that reaches a host fn's parameter taking no untrusted data, or only some sources', the first
         * such found for each set of sources taken.
         */
        final Map<Integer, List<Sink>> sinks = new TreeMap<>();
    }

    private final Program program;
    private final Diagnostics diags;
    private final Map<FnDecl, Summary> summaries = new HashMap<>();
    private final Set<FnDecl> inProgress = new HashSet<>();
    /** The E0803s reported, by place and parameter: an instance and a loop analysed again find the same ones. */
    private final Set<String> reported = new HashSet<>();

    private Taint(Program program, Diagnostics diags) {
        this.program = program;
        this.diags = diags;
    }

    /**
     * Reports E0803 for each place where an untrusted reply reaches a host fn's parameter that takes none, and sets
     * {@link FnDecl#untrustedResultFrom} of each function whose result may hold one. A program without a host fn whose
     * reply is untrusted has nothing to find.
     */
    static void check(Program program, Diagnostics diags) {
        boolean any = false;
        for (Item item : program.items) any |= item instanceof FnDecl f && f.host && f.untrustedReply != null;
        if (!any) return;
        Taint t = new Taint(program, diags);
        for (Item item : program.items) if (item instanceof FnDecl f && !f.host && !f.generic()) t.summary(f);
        for (Map.Entry<FnDecl, Summary> e : t.summaries.entrySet()) {
            Origin o = e.getValue().result.origin();
            if (o != null) e.getKey().untrustedResultFrom = o.host;
        }
    }

    private Summary summary(FnDecl f) {
        Summary s = summaries.get(f);
        if (s != null) return s;
        if (f.host || !inProgress.add(f)) return new Summary();  // a cycle cannot be: the program has no recursion
        s = new Analysis(f).run();
        inProgress.remove(f);
        summaries.put(f, s);
        return s;
    }

    /** The label of a function used as a value: the untrusted reply a call of it may return whatever its arguments. */
    private Label fnValue(FnDecl g) {
        if (g == null) return Label.CLEAN;
        if (g.host) return g.untrustedReply == null ? Label.CLEAN : Label.from(new Origin(g.name, g.nameSpan, g.replySource));
        return summary(g).result.originOnly();
    }

    /** For each parameter of {@code g} that takes no untrusted data, directly or further on, the place it reaches. */
    private Map<Integer, List<Sink>> sinksOf(FnDecl g) {
        Map<Integer, List<Sink>> out = new TreeMap<>();
        if (!g.host) {
            summary(g).sinks.forEach((i, ss) -> {
                List<Sink> l = new ArrayList<>();
                for (Sink s : ss) l.add(s.through(g.name));
                out.put(i, l);
            });
            return out;
        }
        for (int i = 0; i < g.params.size(); i++) {
            Param p = g.params.get(i);
            // `untrusted` takes outside data of every source; `untrusted<web>` only that of those it names.
            if (p.untrusted() && p.sources().isEmpty()) continue;
            out.put(i, List.of(new Sink(g.name, p.name(), List.of(), Set.copyOf(p.sources()))));
        }
        return out;
    }

    /** The analysis of one function's body, run until what its variables may hold stops growing. */
    private final class Analysis {
        private final FnDecl fn;
        private final Summary summary = new Summary();
        private final Map<LocalVar, Label> env = new HashMap<>();
        private final Map<Loop, Label> loopValues = new HashMap<>();
        private boolean changed;

        Analysis(FnDecl fn) {
            this.fn = fn;
        }

        Summary run() {
            for (int i = 0; i < fn.paramVars.size(); i++) env.put(fn.paramVars.get(i), Label.param(i));
            // Each pass can only add to what a variable holds, and there are finitely many labels: it ends.
            do {
                changed = false;
                block(fn.body);
            } while (changed);
            for (int i = 0; i < fn.paramVars.size(); i++) {
                if (fn.paramVars.get(i).byRef) summary.mutOut.put(i, env.get(fn.paramVars.get(i)));
            }
            return summary;
        }

        private Label of(LocalVar v) {
            return v == null ? Label.CLEAN : env.getOrDefault(v, Label.CLEAN);
        }

        private void assign(LocalVar v, Label l) {
            if (v == null || l.clean()) return;
            Label old = of(v);
            Label now = old.join(l);
            if (!now.equals(old)) {
                env.put(v, now);
                changed = true;
            }
        }

        private void returns(Label l) {
            Label now = summary.result.join(l);
            if (!now.equals(summary.result)) {
                summary.result = now;
                changed = true;
            }
        }

        /** {@code data} reaches {@code sink} at {@code at}: E0803 for an untrusted reply, a sink of this function for a parameter. */
        private void reaches(Label data, Sink sink, Span at) {
            Origin o = null;
            for (Origin x : data.origins.values()) {
                if (!sink.accepts.contains(x.source)) {
                    o = x;
                    break;
                }
            }
            if (o != null && reported.add(at.where(null) + ":" + at.length() + ":" + sink)) {
                String path = sink.via.isEmpty() ? "" : "goes there through " + String.join("() and ", sink.via) + "(), and ";
                String from = o.source.isEmpty() ? "" : ", from untrusted<" + o.source + ">";
                if (sink.host.isEmpty()) {
                    String reads = sink.via.isEmpty() ? "a closure here reads `" + sink.param + "`, which "
                        : "a closure in " + sink.via.get(sink.via.size() - 1) + "() reads `" + sink.param + "`, and this " + path;
                    diags.error(Code.E0803, at, reads + "may come from the "
                            + "untrusted reply of " + o.host + from + " (" + line(o.call, at) + "); a closure takes no untrusted data "
                            + "in the variables it reads",
                        "check the value and turn it into one of the program's own before the closure reads it, e.g. match it "
                            + "against what you accept; or, where that is intended, vouch for it with trust(...)");
                } else if (sink.accepts.isEmpty()) {
                    diags.error(Code.E0803, at, "`" + sink.param + "` of host fn " + sink.host + " takes no untrusted data, but this "
                            + path + "may come from the untrusted reply of " + o.host + from + " (" + line(o.call, at) + ")",
                        "check the value and turn it into one of the program's own, e.g. match it against what you accept; mark the "
                            + "parameter `" + sink.param + ": untrusted ...` if the host treats it as outside data; or, where that is "
                            + "intended, vouch for it with trust(...)");
                } else {
                    String takes = "untrusted<" + String.join(", ", new TreeSet<>(sink.accepts)) + ">";
                    diags.error(Code.E0803, at, "`" + sink.param + "` of host fn " + sink.host + " takes outside data only from "
                            + takes + ", but this " + path + "may come from the untrusted reply of " + o.host
                            + (o.source.isEmpty() ? ", which names no source" : from) + " (" + line(o.call, at) + ")",
                        o.source.isEmpty()
                            ? "name the source of " + o.host + "'s reply, as in -> untrusted<web> T, and add it to `" + sink.param
                                + "` if the host may take it; or check the value and turn it into one of the program's own"
                            : "add the source to `" + sink.param + ": untrusted<" + String.join(", ", new TreeSet<>(sink.accepts))
                                + ", " + o.source + "> ...` if the host may take it; or check the value and turn it into one of "
                                + "the program's own, e.g. match it against what you accept");
                }
            }
            for (int i : data.params) {
                List<Sink> l = summary.sinks.computeIfAbsent(i, k -> new ArrayList<>());
                if (l.stream().noneMatch(s -> s.accepts.equals(sink.accepts))) {
                    l.add(sink);
                    changed = true;
                }
            }
        }

        /** "line 12", or "lib/web.al line 12" when {@code s} is in another file than {@code from}. */
        private static String line(Span s, Span from) {
            return (s.file() == null || s.file() == from.file() ? "" : s.file().path + " ") + "line " + s.line();
        }

        /** A call of a function value of type {@code type}: it may be any function the program uses as a value of that type. */
        private void dynamicCall(Type type, List<Label> args, Span at) {
            if (args.stream().allMatch(Label::clean)) return;
            for (FnDecl v : program.functionValues) {
                if (!v.fnType().equals(type)) continue;
                sinksOf(v).forEach((i, ss) -> {
                    if (i < args.size()) for (Sink s : ss) reaches(args.get(i), s, at);
                });
            }
        }

        // ------------------------------------------------------------- statements

        private void block(Block b) {
            if (b == null) return;
            for (Stmt s : b.stmts()) stmt(s);
        }

        private void bind(Pattern p, Label l) {
            for (BindPat b : alang.ast.Ast.allBindings(p)) assign(b.var, l);
        }

        private void stmt(Stmt s) {
            switch (s) {
                case Let l -> assign(l.var, expr(l.init));
                case Destructure d -> {
                    bind(d.pattern, expr(d.init));
                    block(d.elseBlock);
                }
                case Assign a -> {
                    Label v = expr(a.value).join(place(a.target));
                    assign(root(a.target), v);
                }
                case If i -> {
                    for (Expr c : i.conds) expr(c);
                    for (Block b : i.blocks) block(b);
                    block(i.elseBlock);
                }
                case While w -> {
                    Label v = expr(w.cond);
                    if (w.pattern != null) bind(w.pattern, v);
                    expr(w.limit);
                    expr(w.guard);
                    block(w.body);
                }
                case For f -> {
                    Label v = expr(f.from).join(expr(f.to)).join(expr(f.step));
                    assign(f.var, v);
                    assign(f.indexVar, v);
                    block(f.body);
                    // `for x in mut xs`: x is each element itself, so what the body puts in x, it puts in xs.
                    if (f.inPlace) assign(root(f.from), of(f.var));
                }
                case Match m -> {
                    Label v = expr(m.subject);
                    for (Arm arm : m.arms) {
                        bind(arm.pattern(), v);
                        expr(arm.guard());
                        block(arm.body());
                    }
                }
                case Break b -> {
                    if (b.value != null && b.target != null) {
                        Label v = expr(b.value);
                        Label old = loopValues.getOrDefault(b.target, Label.CLEAN);
                        Label now = old.join(v);
                        if (!now.equals(old)) {
                            loopValues.put(b.target, now);
                            changed = true;
                        }
                    }
                }
                case Return r -> {
                    if (r.value != null) returns(expr(r.value));
                }
                case Assert a -> expr(a.cond);
                case ExprStmt e -> expr(e.expr);
                case Continue c -> { }
            }
        }

        /** The variable a place such as {@code xs[i].name} is part of, or null. */
        private LocalVar root(Expr target) {
            return switch (target) {
                case Name n -> n.local;
                case FieldAccess f -> root(f.target);
                case Index i -> root(i.target);
                case SliceExpr s -> root(s.target);
                default -> null;
            };
        }

        /** The labels of the indexes a place is written at: {@code xs[i] = v} with an untrusted i taints xs. */
        private Label place(Expr target) {
            return switch (target) {
                case FieldAccess f -> place(f.target);
                case Index i -> place(i.target).join(expr(i.index));
                case SliceExpr s -> place(s.target).join(expr(s.from)).join(expr(s.to));
                default -> Label.CLEAN;
            };
        }

        // ------------------------------------------------------------- expressions

        private Label exprs(List<Expr> es) {
            Label l = Label.CLEAN;
            for (Expr e : es) l = l.join(expr(e));
            return l;
        }

        private Label expr(Expr e) {
            if (e == null) return Label.CLEAN;
            return switch (e) {
                case IntLit x -> Label.CLEAN;
                case FloatLit x -> Label.CLEAN;
                case StrLit x -> Label.CLEAN;
                case BoolLit x -> Label.CLEAN;
                case Name n -> n.local != null ? of(n.local) : n.function != null ? fnValue(n.function) : Label.CLEAN;
                case FieldAccess f -> f.function != null ? fnValue(f.function) : f.constant != null ? Label.CLEAN : expr(f.target);
                case Index i -> expr(i.target).join(expr(i.index));
                case SliceExpr s -> expr(s.target).join(expr(s.from)).join(expr(s.to));
                case Call c -> call(c);
                case VariantCall v -> {
                    if (v.asCall != null) yield call(v.asCall);
                    if (v.asValueCall != null) yield expr(v.asValueCall);
                    Label l = Label.CLEAN;
                    if (v.args != null) for (Arg a : v.args) l = l.join(expr(a.expr()));
                    yield l;
                }
                case CallValue cv -> {
                    Label callee = expr(cv.callee);
                    List<Label> args = new ArrayList<>();
                    for (Arg a : cv.args) args.add(expr(a.expr()));
                    dynamicCall(cv.callee.type, args, cv.span);
                    Label l = callee;
                    for (Label a : args) l = l.join(a);
                    yield l;
                }
                case StructLit s -> {
                    Label l = expr(s.base);
                    for (FieldInit f : s.fields) l = l.join(expr(f.value()));
                    yield l;
                }
                case Convert c -> expr(c.arg);
                case Resize r -> expr(r.arg);
                case Unary u -> expr(u.operand);
                case Binary b -> expr(b.left).join(expr(b.right));
                case Try t -> {
                    // A failure is returned as it is: Result.Err(why) of an untrusted reply goes back to the caller.
                    Label l = expr(t.inner);
                    returns(l);
                    yield l;
                }
                case TupleLit t -> exprs(t.elems);
                case ArrayLit a -> exprs(a.elems);
                case Repeat r -> expr(r.value).join(expr(r.count));
                case MatchExpr m -> {
                    Label v = expr(m.subject);
                    Label l = Label.CLEAN;
                    for (ExprArm arm : m.arms) {
                        bind(arm.pattern(), v);
                        expr(arm.guard());
                        l = l.join(expr(arm.value()));
                    }
                    yield l;
                }
                case LoopExpr le -> {
                    stmt(le.loop);
                    yield loopValues.getOrDefault(le.loop, Label.CLEAN).join(expr(le.otherwise));
                }
                case IfExpr i -> {
                    expr(i.cond);
                    yield expr(i.then).join(expr(i.otherwise));
                }
                case Lambda l -> {
                    // A closure takes no untrusted data in the variables it copies: a call of it, by whatever it is
                    // passed to, follows its parameters only.
                    for (LocalVar outer : l.fn.captures.values()) {
                        reaches(of(outer), new Sink("", outer.name, List.of(), Set.of()), l.span);
                    }
                    yield fnValue(l.fn);
                }
            };
        }

        private Label call(Call c) {
            List<Label> args = new ArrayList<>();
            for (Arg a : c.args) args.add(expr(a.expr()));
            Label all = Label.CLEAN;
            for (Label a : args) all = all.join(a);
            if (c.builtin != null) {
                if (c.builtin == Builtin.TRUST) return Label.CLEAN;
                // any, transform, sort_by, ...: the function they are given gets the other arguments' values, not its own.
                Label data = Label.CLEAN;
                for (int i = 0; i < args.size(); i++) if (!(c.args.get(i).expr().type instanceof Type.FnT)) data = data.join(args.get(i));
                if (c.fnArg != null) {
                    for (List<Sink> ss : sinksOf(c.fnArg).values()) for (Sink s : ss) reaches(data, s, c.span);
                    all = all.join(fnValue(c.fnArg));
                } else if (c.fnArgLocal != null && c.fnArgLocal.type instanceof Type.FnT ft) {
                    List<Label> each = new ArrayList<>();
                    for (int i = 0; i < ft.params().size(); i++) each.add(data);
                    dynamicCall(ft, each, c.span);
                }
                for (Arg a : c.args) if (a.mut()) assign(root(a.expr()), all);
                return all;
            }
            if (c.fn != null) {
                FnDecl f = c.fn;
                Map<Integer, List<Sink>> sinks = sinksOf(f);
                sinks.forEach((i, ss) -> {
                    if (i < args.size()) for (Sink s : ss) reaches(args.get(i), s, c.args.get(i).span());
                });
                if (f.host) return f.untrustedReply == null ? Label.CLEAN : Label.from(new Origin(f.name, c.span, f.replySource));
                Summary s = summary(f);
                Label result = s.result.originOnly();
                for (int i : s.result.params) if (i < args.size()) result = result.join(args.get(i));
                for (Map.Entry<Integer, Label> m : s.mutOut.entrySet()) {
                    int i = m.getKey();
                    if (i >= c.args.size()) continue;
                    Label out = m.getValue().originOnly();
                    for (int j : m.getValue().params) if (j < args.size()) out = out.join(args.get(j));
                    assign(root(c.args.get(i).expr()), out);
                }
                return result;
            }
            if (c.fnParam != null) {
                if (c.fnParam.type instanceof Type.FnT ft) dynamicCall(ft, args, c.span);
                return of(c.fnParam).join(all);
            }
            if (c.asExpr != null) return expr(c.asExpr);
            return all;
        }
    }
}
