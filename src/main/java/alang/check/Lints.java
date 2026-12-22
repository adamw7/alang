package alang.check;

import alang.ast.*;
import alang.ast.Ast.*;
import alang.diag.*;
import alang.types.PrimKind;
import alang.types.Type;
import java.math.BigInteger;
import java.util.*;
import java.util.function.Function;

/**
 * Warnings for code that checks and runs but does not do what it seems to, beside those of {@link Uses}: a `var` or `mut`
 * nothing needs (W0309), an assigned value never read (W0310), a declaration or import never used (W0311), a comparison
 * that always gives the same answer (W0312), a condition an earlier branch already took (W0313), a loop that never
 * repeats (W0314) and a label nothing names (W0315). Most follow lints of rustc and Clippy.
 *
 * <p>They look only at programs without errors. A function with type parameters or `_` capacities is looked at as its
 * first instance: its own body is not checked, and all instances have the same statements.
 */
final class Lints {
    private final Program program;
    private final Diagnostics diags;
    private final Function<Expr, String> text;

    private Lints(Program program, Diagnostics diags, Function<Expr, String> text) {
        this.program = program;
        this.diags = diags;
        this.text = text;
    }

    /** Reports the warnings; {@code text} gives an expression's source text. */
    static void check(Program program, Diagnostics diags, Function<Expr, String> text) {
        Lints l = new Lints(program, diags, text);
        for (Item item : program.items) {
            if (!(item instanceof Routine r)) continue;
            if (r instanceof FnDecl f && f.generic()) {
                if (f.instances.isEmpty()) continue;
                r = f.instances.values().iterator().next();
            }
            Uses.Scan scan = new Uses.Scan();
            if (r instanceof FnDecl f) {
                for (Expr e : f.requires) scan.read(e);
                for (Expr e : f.ensures) scan.read(e);
            }
            scan.block(r.body);
            if (r instanceof FnDecl f) l.needlessMutParams(f, scan);
            l.needlessVars(r.body, scan);
            // A test that means a trap may assign a value only to reach it.
            if (!(r instanceof TestDecl t && t.expectedTrap != null)) l.lostValues(r, scan);
            l.new Walk(r instanceof FnDecl f && !f.typeArgs.isEmpty()).routine(r);
        }
        l.unusedDeclarations();
    }

    private static boolean kept(String name) {
        return name.startsWith("_");
    }

    // =================================================================== W0309

    /** No other declaration can need the `mut`: function values, host fns and the functions of an interface have none. */
    private void needlessMutParams(FnDecl f, Uses.Scan scan) {
        for (LocalVar v : f.paramVars) {
            // One never used at all is part of a signature still being written, say; what it is for is not known.
            if (!v.byRef || kept(v.name) || scan.changed.contains(v) || !scan.read.contains(v)) continue;
            diags.warning(Code.W0309, v.span, "`" + f.name + "` takes `" + v.name + "` as `mut` but never changes it",
                "remove `mut` here and in the calls: a parameter without it cannot change the caller's variable");
        }
    }

    private void needlessVars(Block body, Uses.Scan scan) {
        for (Let l : scan.lets) {
            LocalVar v = l.var;
            // One never read either is W0304.
            if (!l.mutable || v == null || kept(v.name) || scan.changed.contains(v) || !scan.read.contains(v)) continue;
            needlessVar(l.span, l.nameSpan, "`" + v.name + "` is never changed");
        }
        for (Destructure d : scan.destructures) {
            if (!d.mutable) continue;
            List<BindPat> names = Ast.bindings(d.pattern);
            if (names.isEmpty() || names.stream().anyMatch(b -> b.var == null || scan.changed.contains(b.var))) continue;
            needlessVar(d.span, d.pattern.span, "nothing this pattern names is ever changed");
        }
    }

    private void needlessVar(Span stmt, Span at, String message) {
        Span word = new Span(stmt.line(), stmt.col(), 3, stmt.file());
        boolean fix = source(word).text(word).equals("var");
        diags.fixable(Code.W0309, at, message, "declare it with let", fix ? List.of(new Edit(word, "let")) : List.of());
    }

    private Source source(Span s) {
        return s.file() == null ? diags.source() : s.file();
    }

    // =================================================================== W0310

    /**
     * Assignments whose value nothing reads: a backward pass over the routine that keeps the variables whose value may
     * still be read (by slot). What is live where each loop starts over is kept from pass to pass, and grows until a pass
     * changes nothing; only then does one more pass report. So the work does not multiply with the nesting of loops.
     */
    private void lostValues(Routine r, Uses.Scan whole) {
        new Liveness(whole).run(r.body);
    }

    private final class Liveness {
        private final Uses.Scan whole;
        private final Map<Loop, BitSet> heads = new IdentityHashMap<>();
        private final Map<Loop, BitSet> exits = new IdentityHashMap<>();
        private final Deque<Loop> loops = new ArrayDeque<>();
        private boolean grew;
        private boolean report;

        Liveness(Uses.Scan whole) {
            this.whole = whole;
        }

        void run(Block body) {
            do {
                grew = false;
                block(body, new BitSet());
            } while (grew);
            report = true;
            block(body, new BitSet());
        }

        /** What is live before b, given what is live after it. */
        private BitSet block(Block b, BitSet after) {
            BitSet live = after;
            for (int i = b.stmts().size() - 1; i >= 0; i--) live = stmt(b.stmts().get(i), live);
            return live;
        }

        private BitSet stmt(Stmt s, BitSet after) {
            return switch (s) {
                case Let l -> {
                    BitSet live = copy(after);
                    if (l.var != null) live.clear(l.var.slot);
                    yield value(l.init, live);
                }
                case Assign a -> assign(a, after);
                case Destructure d -> {
                    BitSet live = copy(after);
                    if (d.elseBlock != null) live.or(block(d.elseBlock, after));
                    yield value(d.init, live);
                }
                case If i -> {
                    BitSet live = i.elseBlock == null ? copy(after) : copy(block(i.elseBlock, after));
                    for (Block b : i.blocks) live.or(block(b, after));
                    for (Expr c : i.conds) reads(c, live);
                    yield live;
                }
                case Match m -> {
                    BitSet live = new BitSet();
                    for (Arm a : m.arms) {
                        live.or(block(a.body(), after));
                        if (a.guard() != null) reads(a.guard(), live);
                    }
                    reads(m.subject, live);
                    yield live;
                }
                case Loop l -> loop(l, after);
                case Break b -> {
                    Loop to = b.target != null ? b.target : loops.peek();
                    BitSet live = copy(exits.getOrDefault(to, after));
                    yield b.value == null ? live : value(b.value, live);
                }
                case Continue c -> copy(heads.getOrDefault(c.target != null ? c.target : loops.peek(), after));
                case Return r -> r.value == null ? new BitSet() : value(r.value, new BitSet());
                case Assert a -> reads(a.cond, copy(after));
                case ExprStmt e -> reads(e.expr, copy(after));
            };
        }

        private BitSet assign(Assign a, BitSet after) {
            Name root = Checker.rootName(a.target);
            LocalVar v = root == null ? null : root.local;
            if (report && a.op == null && same(a.target, a.value)) {
                diags.warning(Code.W0310, a.span, "`" + text.apply(a.target) + "` is assigned its own value, which changes nothing",
                    "remove the assignment, or assign the value that was meant");
            } else if (report && v != null && !v.byRef && !kept(v.name) && !after.get(v.slot) && whole.read.contains(v)) {
                diags.warning(Code.W0310, a.target.span, "what is assigned to `" + text.apply(a.target) + "` here is never read",
                    "on every path after it `" + v.name + "` gets another value or is not used: use the value, or remove the assignment");
            }
            BitSet live = copy(after);
            if (v != null) live.set(v.slot, a.op != null || !(a.target instanceof Name));
            for (Expr e = a.target; ; ) {
                if (e instanceof Index ix) {
                    reads(ix.index, live);
                    e = ix.target;
                } else if (e instanceof FieldAccess f) {
                    e = f.target;
                } else {
                    break;
                }
            }
            return value(a.value, live);
        }

        private BitSet loop(Loop l, BitSet after) {
            BitSet head = heads.computeIfAbsent(l, k -> new BitSet());
            BitSet before = copy(head);
            head.or(after);
            exits.put(l, copy(after));
            loops.push(l);
            switch (l) {
                case While w -> {
                    head.or(block(w.body, copy(head)));
                    if (w.guard != null) reads(w.guard, head);
                    reads(w.cond, head);
                    reads(w.limit, head);
                }
                case For f -> {
                    head.or(block(f.body, copy(head)));
                    // A collection the body leaves alone is read where it is, again for each element.
                    reads(f.from, head);
                    if (f.to != null) reads(f.to, head);
                    if (f.step != null) reads(f.step, head);
                }
            }
            loops.pop();
            if (!head.equals(before)) grew = true;
            return copy(head);
        }

        /** What is live before the whole value e of a statement, which a loop may give. */
        private BitSet value(Expr e, BitSet live) {
            return e instanceof LoopExpr l ? loop(l.loop, value(l.otherwise, live)) : reads(e, live);
        }

        /** Adds what e reads to live; a variable given as `mut` counts as read, as a call may read it. */
        private BitSet reads(Expr e, BitSet live) {
            Uses.Scan s = new Uses.Scan();
            s.read(e);
            for (LocalVar v : s.read) live.set(v.slot);
            for (LocalVar v : s.changed) live.set(v.slot);
            return live;
        }

        private static BitSet copy(BitSet b) {
            return (BitSet) b.clone();
        }
    }

    // =================================================================== W0312 to W0315

    /** One pass over a routine for what shows in a single statement or expression. */
    private final class Walk {
        /** Whether types stand for type parameters: what a comparison gives for one of them says nothing of others. */
        private final boolean typesVary;

        Walk(boolean typesVary) {
            this.typesVary = typesVary;
        }

        void routine(Routine r) {
            if (r instanceof FnDecl f) {
                f.requires.forEach(this::expr);
                f.ensures.forEach(this::expr);
            }
            block(r.body);
        }

        private void block(Block b) {
            b.stmts().forEach(this::stmt);
        }

        private void stmt(Stmt s) {
            if (s instanceof If i) repeated(i.conds);
            if (s instanceof Loop l) loop(l);
            s.forEachPart(this::expr, this::block);
        }

        private void expr(Expr e) {
            switch (e) {
                case Binary b -> comparison(b);
                case IfExpr i -> {
                    List<Expr> conds = new ArrayList<>();
                    for (Expr x = i; x instanceof IfExpr n; x = n.otherwise) conds.add(n.cond);
                    repeated(conds);
                }
                case LoopExpr l -> {
                    stmt(l.loop);
                    expr(l.otherwise);
                }
                default -> { }
            }
            e.parts().forEach(this::expr);
        }

        private void repeated(List<Expr> conds) {
            for (int k = 1; k < conds.size(); k++) {
                for (int j = 0; j < k; j++) {
                    if (!same(conds.get(j), conds.get(k))) continue;
                    Span first = conds.get(j).span;
                    diags.warning(Code.W0313, conds.get(k).span, "this condition is the same as the one on line " + first.line()
                            + ", so its branch never runs",
                        "write the condition that was meant, or remove the branch");
                    break;
                }
            }
        }

        private void comparison(Binary b) {
            if (b.op.isLogic()) {
                if (same(b.left, b.right)) {
                    diags.warning(Code.W0312, b.span, "both sides of `" + b.op.text + "` are `" + text.apply(b.left) + "`",
                        "write the other condition that was meant, or just one of them");
                }
                return;
            }
            if (!b.op.isEquality() && !b.op.isOrdering()) return;
            if (nan(b.left) != nan(b.right)) {
                String x = text.apply(nan(b.left) ? b.right : b.left);
                always(b, b.op == BinOp.NE, "NaN is not equal to, below or above anything", "ask with is_nan(" + x + ")");
            } else if (same(b.left, b.right) && !constant(b.left)) {
                String x = text.apply(b.left);
                // Of floats, x < x is false for NaN too; the others tell NaN from the rest.
                if (b.op != BinOp.LT && b.op != BinOp.GT && Type.isFloat(b.left.type)) {
                    diags.warning(Code.W0312, b.span, "`" + text.apply(b) + "` compares a value with itself, which only tells whether it is NaN",
                        "ask with " + (b.op == BinOp.NE ? "" : "not ") + "is_nan(" + x + ")");
                } else if (b.op == BinOp.LT || b.op == BinOp.GT || !holdsFloat(b.left.type)) {
                    always(b, b.op == BinOp.EQ || b.op == BinOp.LE || b.op == BinOp.GE, "both sides are the same",
                        "compare with the value that was meant");
                }
            } else if (!typesVary) {
                BigInteger right = literal(b.right);
                BigInteger left = literal(b.left);
                if (right != null && left == null) range(b, b.left, b.op, right);
                else if (left != null && right == null) range(b, b.right, flipped(b.op), left);
            }
        }

        /** Whether `x op c` is the same for every value x can have. */
        private void range(Binary b, Expr x, BinOp op, BigInteger c) {
            if (!(x.type instanceof Type.Prim p) || !p.kind().isInt()) return;
            boolean length = x instanceof Call call && (call.builtin == Builtin.LEN || call.builtin == Builtin.CHAR_COUNT);
            PrimKind k = p.kind();
            BigInteger lo = length ? BigInteger.ZERO : k.min();
            boolean aboveLo = lo.compareTo(c) >= 0;
            boolean pastLo = lo.compareTo(c) > 0;
            boolean belowHi = k.max().compareTo(c) <= 0;
            boolean pastHi = k.max().compareTo(c) < 0;
            Boolean answer = switch (op) {
                case LT -> aboveLo ? Boolean.FALSE : pastHi ? Boolean.TRUE : null;
                case GE -> aboveLo ? Boolean.TRUE : pastHi ? Boolean.FALSE : null;
                case GT -> belowHi ? Boolean.FALSE : pastLo ? Boolean.TRUE : null;
                case LE -> belowHi ? Boolean.TRUE : pastLo ? Boolean.FALSE : null;
                case EQ -> pastLo || pastHi ? Boolean.FALSE : null;
                case NE -> pastLo || pastHi ? Boolean.TRUE : null;
                default -> null;
            };
            if (answer == null) return;
            String why = length ? "a length is never below 0"
                : k.isInt() && !k.signed && aboveLo ? k.name + " is never below 0"
                : k.name + " goes from " + k.min() + " to " + k.max();
            always(b, answer, why, "compare with the bound that was meant, or remove the comparison");
        }

        private void always(Binary b, boolean answer, String why, String hint) {
            diags.warning(Code.W0312, b.span, "`" + text.apply(b) + "` is always " + answer + ": " + why, hint);
        }

        private void loop(Loop l) {
            Block body = l instanceof While w ? w.body : ((For) l).body;
            Jumps jumps = new Jumps(l);
            jumps.block(body, false);
            if (l.label != null && !jumps.named && !kept(l.label)) {
                diags.fixable(Code.W0315, l.labelSpan, "no break or continue names the label `" + l.label + "`",
                    "remove it, or name it where this loop was meant: break " + l.label + ";", labelEdit(l));
            }
            if (jumps.continues || completes(body)) return;
            String hint;
            if (l instanceof While) {
                hint = "put what leaves the loop inside an if, or write if in place of while";
            } else {
                For f = (For) l;
                boolean elements = f.isRange() || f.pieces() == null && (f.from.type instanceof Type.ListT
                    || f.from.type instanceof Type.ArrayT || f.from.type instanceof Type.Str);
                if (!elements) return;
                hint = "put what leaves the loop inside an if"
                    + (f.isRange() ? "" : ", or take one element without a loop: first(" + text.apply(f.from) + ")");
            }
            diags.warning(Code.W0314, l.span, "this loop never repeats: every path through its body leaves it", hint);
        }

        /** The edit that deletes `label: ` before its loop, when the loop starts on the same line. */
        private List<Edit> labelEdit(Loop l) {
            Span s = l.labelSpan;
            String rest = source(s).text(new Span(s.line(), s.col() + s.length(), Integer.MAX_VALUE / 2, s.file()));
            int n = 0;
            while (n < rest.length() && (rest.charAt(n) == ' ' || rest.charAt(n) == ':')) n++;
            boolean here = rest.startsWith("while", n) || rest.startsWith("for", n);
            return here ? List.of(new Edit(new Span(s.line(), s.col(), s.length() + n, s.file()), "")) : List.of();
        }
    }

    /** Whether running b may reach its end, as far as its returns, breaks and continues tell. */
    private static boolean completes(Block b) {
        for (Stmt s : b.stmts()) if (!completes(s)) return false;
        return true;
    }

    private static boolean completes(Stmt s) {
        return switch (s) {
            case Return r -> false;
            case Break b -> false;
            case Continue c -> false;
            case If i -> i.elseBlock == null || completes(i.elseBlock) || i.blocks.stream().anyMatch(Lints::completes);
            case Match m -> m.arms.stream().anyMatch(a -> completes(a.body()));
            default -> true;
        };
    }

    /** The jumps in the body of a loop: whether one starts it over, and whether one names its label. */
    private static final class Jumps {
        private final Loop loop;
        boolean continues;
        boolean named;

        Jumps(Loop loop) {
            this.loop = loop;
        }

        /** {@code inner}: whether b is in a loop of its own, so that a jump without a label is not this loop's. */
        void block(Block b, boolean inner) {
            for (Stmt s : b.stmts()) stmt(s, inner);
        }

        private void stmt(Stmt s, boolean inner) {
            if (s instanceof Break b && b.label != null && b.target == loop) named = true;
            if (s instanceof Continue c) {
                if (c.label == null ? !inner : c.target == loop) continues = true;
                if (c.label != null && c.target == loop) named = true;
            }
            boolean in = inner || s instanceof Loop;
            s.forEachPart(e -> expr(e, inner), b -> block(b, in));
        }

        private void expr(Expr e, boolean inner) {
            if (e instanceof LoopExpr l) stmt(l.loop, inner);
        }
    }

    // =================================================================== expressions

    private static boolean nan(Expr e) {
        return e instanceof Convert c && c.arg instanceof FloatLit f && f.named && Double.isNaN(f.value);
    }

    /** The integer e is written as, `3`, `-3` or `u8.MAX`, or null. */
    private static BigInteger literal(Expr e) {
        return switch (e) {
            case IntLit i -> i.value;
            case Convert c when c.arg instanceof IntLit i && Type.isInt(c.type) -> i.value;
            case Unary u when u.op == UnOp.NEG && u.operand instanceof IntLit i -> i.value.negate();
            default -> null;
        };
    }

    /** Whether a value of type t may hold a float, so that one with a NaN in it does not equal itself. */
    private static boolean holdsFloat(Type t) {
        return switch (t) {
            case Type.Prim p -> p.kind().isFloat;
            case Type.Str s -> false;
            case Type.ListT l -> holdsFloat(l.elem());
            case Type.ArrayT a -> holdsFloat(a.elem());
            case Type.DequeT d -> holdsFloat(d.elem());
            case Type.SetT x -> holdsFloat(x.elem());
            case Type.MapT m -> holdsFloat(m.key()) || holdsFloat(m.value());
            case Type.TupleT x -> x.elems().stream().anyMatch(Lints::holdsFloat);
            case Type.StructT x -> x.decl().fields.stream().anyMatch(f -> holdsFloat(f.type));
            case Type.EnumT x -> x.decl().variants.stream().anyMatch(v -> v.payload.stream().anyMatch(Lints::holdsFloat));
            default -> true;
        };
    }

    private static BinOp flipped(BinOp op) {
        return switch (op) {
            case LT -> BinOp.GT;
            case LE -> BinOp.GE;
            case GT -> BinOp.LT;
            case GE -> BinOp.LE;
            default -> op;
        };
    }

    /** Whether e names no variable: comparing it is a statement about constants. */
    private static boolean constant(Expr e) {
        return !(e instanceof Name n && n.local != null) && e.parts().stream().allMatch(Lints::constant);
    }

    /**
     * Whether a and b, evaluated one after the other, surely have the same value: the same places, literals, operators and
     * pure builtins. Anything else, a call of a function too, counts as different.
     */
    private static boolean same(Expr a, Expr b) {
        boolean alike = switch (a) {
            case Name x -> b instanceof Name y && x.name.equals(y.name) && x.local == y.local && x.constant == y.constant
                && (x.local != null || x.constant != null);
            case FieldAccess x -> b instanceof FieldAccess y && x.name.equals(y.name) && x.variant == y.variant
                && x.constant == y.constant && x.function == y.function;
            case Index x -> b instanceof Index;
            case IntLit x -> b instanceof IntLit y && x.value.equals(y.value);
            case FloatLit x -> b instanceof FloatLit y && Double.compare(x.value, y.value) == 0;
            case StrLit x -> b instanceof StrLit y && Arrays.equals(x.value, y.value);
            case BoolLit x -> b instanceof BoolLit y && x.value == y.value;
            case Unary x -> b instanceof Unary y && x.op == y.op;
            case Binary x -> b instanceof Binary y && x.op == y.op;
            case Convert x -> b instanceof Convert y && x.target == y.target;
            case Call x -> b instanceof Call y && x.builtin != null && x.builtin == y.builtin && x.builtin.pure && x.asExpr == null
                && x.fnArg == null && x.fnArgLocal == null && !x.hasMutArg() && !y.hasMutArg();
            default -> false;
        };
        if (!alike) return false;
        // The target of `Color.Red` or `ns.LIMIT` names no value.
        if (a instanceof FieldAccess f && (f.variant != null || f.constant != null || f.function != null)) return true;
        List<Expr> as = a.parts();
        List<Expr> bs = b.parts();
        if (as.size() != bs.size()) return false;
        for (int i = 0; i < as.size(); i++) if (!same(as.get(i), bs.get(i))) return false;
        return true;
    }

    // =================================================================== W0311

    private void unusedDeclarations() {
        Names all = new Names();
        Names main = new Names();
        // A file that neither runs nor serves anything is a library: what it declares is for its importers, unless private.
        boolean library = true;
        for (Item item : program.items) {
            all.item(item);
            if (!inMain(item.span)) continue;
            main.item(item);
            if (item instanceof FnDecl f && (f.tool || f.name.equals("main"))) library = false;
        }
        for (Item item : program.items) {
            String kind = switch (item) {
                case ConstDecl c when c.defaultOf == null && c.fieldOf == null -> "constant";
                case StructDecl s when s.generics.origin == null -> "struct";
                case EnumDecl e when e.generics.origin == null -> "enum";
                case TypeAlias a -> "type";
                case InterfaceDecl i -> "interface";
                default -> null;
            };
            if (kind == null || item.builtin || kept(item.name) || !item.priv && (library || !inMain(item.span))
                || all.names.contains(item.name)) continue;
            // A function of the interface may be called without its name.
            if (item instanceof InterfaceDecl i && i.ops.stream().anyMatch(op -> all.names.contains(op.name))) continue;
            diags.warning(Code.W0311, item.span, kind + " `" + item.name + "` is never used", "use it, or remove it");
        }
        for (Import imp : program.imports) {
            if (imp.alias() != null) {
                if (!kept(imp.alias()) && !main.names.contains(imp.alias())) {
                    diags.warning(Code.W0311, imp.aliasSpan(), "nothing of import `" + imp.alias() + "` is used", "remove the import");
                }
                continue;
            }
            Source file = program.importedFiles.get(imp);
            if (file != null && !brings(joined(file), main.names)) {
                diags.warning(Code.W0311, imp.span(), "nothing of \"" + imp.path() + "\" is used", "remove the import");
            }
        }
    }

    private boolean inMain(Span s) {
        return s.file() == null || program.files.indexOf(s.file()) <= 0;
    }

    /** The files whose names an import of {@code file} brings: its own, and those it imports without `as`. */
    private Set<Source> joined(Source file) {
        Set<Source> out = new LinkedHashSet<>();
        Deque<Source> todo = new ArrayDeque<>(List.of(file));
        while (!todo.isEmpty()) {
            Source at = todo.pop();
            if (!out.add(at)) continue;
            program.importedFiles.forEach((imp, to) -> {
                if (imp.alias() == null && imp.span().file() == at) todo.push(to);
            });
        }
        return out;
    }

    private boolean brings(Set<Source> files, Set<String> names) {
        for (Item item : program.items) {
            if (item.span == null || !files.contains(item.span.file())) continue;
            // An impl has no name to use: a generic call finds it by its type.
            if (item instanceof ImplDecl || names.contains(item.name)) return true;
            if (item instanceof InterfaceDecl i && i.ops.stream().anyMatch(op -> names.contains(op.name))) return true;
        }
        return false;
    }

    /**
     * Every name the source of some declarations uses, whatever it names: ALang has no shadowing, so a declaration whose
     * name is not among them is not used. It reads the declarations as written, those with type parameters included.
     */
    private static final class Names {
        final Set<String> names = new HashSet<>();

        void item(Item item) {
            switch (item) {
                case FnDecl f -> fn(f);
                case TestDecl t -> {
                    for (HostBinding b : t.bindings) {
                        path(b.host());
                        path(b.fn());
                    }
                    block(t.body);
                }
                case StructDecl s -> {
                    for (Field f : s.fields) {
                        type(f.typeRef);
                        expr(f.def);
                    }
                }
                case EnumDecl e -> {
                    for (Variant v : e.variants) v.payloadRefs.forEach(this::type);
                }
                case ConstDecl c -> {
                    type(c.typeRef);
                    expr(c.init);
                }
                case TypeAlias a -> type(a.typeRef);
                case InterfaceDecl i -> i.ops.forEach(this::fn);
                case ImplDecl d -> {
                    path(d.name);
                    type(d.forRef);
                    for (ImplBinding b : d.bindings) path(b.fn());
                }
            }
        }

        private void fn(FnDecl f) {
            f.bounds.forEach(b -> b.forEach(this::path));
            for (Param p : f.params) {
                type(p.typeRef());
                expr(p.def());
            }
            type(f.retRef);
            f.requires.forEach(this::expr);
            f.ensures.forEach(this::expr);
            f.limits.forEach(this::expr);
            if (f.uses != null) {
                for (UsedFn u : f.uses) {
                    path(u.qualifier());
                    path(u.name());
                }
            }
            if (f.body != null) block(f.body);
        }

        /** A name, or several joined by dots. */
        private void path(String name) {
            if (name != null) Collections.addAll(names, name.split("\\."));
        }

        private void block(Block b) {
            b.stmts().forEach(this::stmt);
        }

        private void stmt(Stmt s) {
            switch (s) {
                case Let l -> type(l.typeRef);
                case Destructure d -> {
                    type(d.typeRef);
                    pattern(d.pattern);
                }
                case While w when w.pattern != null -> pattern(w.pattern);
                case Match m -> m.arms.forEach(a -> pattern(a.pattern()));
                default -> { }
            }
            s.forEachPart(this::expr, this::block);
        }

        private void expr(Expr e) {
            if (e == null) return;
            switch (e) {
                case Name n -> path(n.name);
                case FieldAccess f -> path(f.name);
                case Call c -> path(c.name);
                case VariantCall v -> {
                    path(v.qualifier);
                    path(v.enumName);
                    path(v.variantName);
                }
                case StructLit s -> {
                    path(s.qualifier);
                    path(s.name);
                    expr(s.base);
                }
                case Resize r -> type(r.targetRef);
                case MatchExpr m -> m.arms.forEach(a -> pattern(a.pattern()));
                case LoopExpr l -> {
                    stmt(l.loop);
                    expr(l.otherwise);
                }
                case Lambda l -> fn(l.fn);
                default -> { }
            }
            e.parts().forEach(this::expr);
        }

        private void pattern(Pattern p) {
            switch (p) {
                case VariantPat v -> {
                    path(v.qualifier);
                    path(v.enumName);
                    if (v.args != null) v.args.forEach(this::pattern);
                }
                case StructPat s -> {
                    path(s.qualifier);
                    path(s.name);
                    s.fields.forEach(this::pattern);
                }
                case TuplePat t -> t.elems.forEach(this::pattern);
                case ListPat l -> {
                    l.prefix.forEach(this::pattern);
                    l.suffix.forEach(this::pattern);
                }
                case OrPat o -> o.alts.forEach(this::pattern);
                default -> { }
            }
        }

        private void type(TypeRef r) {
            switch (r) {
                case null -> { }
                case NamedRef n -> {
                    path(n.qualifier());
                    path(n.name());
                    n.args().forEach(this::type);
                }
                case StrRef s -> expr(s.cap());
                case ListRef l -> {
                    type(l.elem());
                    expr(l.cap());
                }
                case ArrayRef a -> {
                    type(a.elem());
                    expr(a.len());
                }
                case MapRef m -> {
                    type(m.key());
                    type(m.value());
                    expr(m.cap());
                }
                case SetRef s -> {
                    type(s.elem());
                    expr(s.cap());
                }
                case DequeRef d -> {
                    type(d.elem());
                    expr(d.cap());
                }
                case TupleRef t -> t.elems().forEach(this::type);
                case FnRef f -> {
                    f.params().forEach(this::type);
                    type(f.ret());
                }
                case PrimRef p -> { }
            }
        }
    }
}
