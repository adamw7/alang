package alang.cli;

import alang.ast.Ast;
import alang.ast.Ast.*;
import alang.diag.Source;
import alang.diag.Span;
import java.util.*;

/**
 * The names of a checked program and what each stands for: every declaration (a function, a parameter or variable, a
 * constant, a struct and its fields, an enum and its variants, a type alias) and every place that names it, which the
 * checker resolved. Go to definition, find references and rename all read it.
 */
final class SymbolIndex {
    /** A place that names {@code symbol}; {@code declaration} for the name in its declaration. */
    public record Occurrence(Span span, Object symbol, boolean declaration) {}

    private final List<Occurrence> occurrences = new ArrayList<>();
    private final Map<Object, Span> declarations = new LinkedHashMap<>();

    private SymbolIndex() {}

    /** The index of {@code program}, as checked: names the checker could not resolve are left out. */
    public static SymbolIndex of(Program program) {
        SymbolIndex ix = new SymbolIndex();
        ix.collect(program);
        return ix;
    }

    public List<Occurrence> occurrences() {
        return occurrences;
    }

    /** The occurrence at {@code line} and {@code col} (1-based, code points) of {@code file}, or null. */
    public Occurrence at(Source file, int line, int col) {
        Occurrence best = null;
        for (Occurrence o : occurrences) {
            Span s = o.span();
            if (s.file() != file || s.line() != line || col < s.col() || col > s.col() + s.length()) continue;
            // At the end of one name and the start of the next, the next wins; the narrowest otherwise.
            if (best == null || s.col() > best.span().col() || s.length() < best.span().length()) best = o;
        }
        return best;
    }

    /** Where {@code symbol} is declared, or null for one without a place in the source (a builtin). */
    public Span declaration(Object symbol) {
        return declarations.get(symbol);
    }

    /** Every place that names {@code symbol}, its declaration first when it has one, in source order. */
    public List<Span> references(Object symbol, boolean withDeclaration) {
        List<Span> out = new ArrayList<>();
        Set<Place> seen = new HashSet<>();
        for (Occurrence o : occurrences) {
            if (o.symbol() != symbol || (!withDeclaration && o.declaration())) continue;
            if (seen.add(key(o.span()))) out.add(o.span());
        }
        out.sort(Comparator.comparing((Span s) -> s.file() == null ? "" : s.file().path).thenComparingInt(Span::line)
            .thenComparingInt(Span::col));
        return out;
    }

    /** Where a span starts: its file (the same object for the same file) and position. */
    private record Place(Source file, int line, int col) {}

    private static Place key(Span s) {
        return new Place(s.file(), s.line(), s.col());
    }

    /** The name of a symbol, as it is written. */
    public static String name(Object symbol) {
        return switch (symbol) {
            case Item i -> i.name;
            case LocalVar v -> v.name;
            case Variant v -> v.name;
            case Field f -> f.name;
            default -> String.valueOf(symbol);
        };
    }

    // ------------------------------------------------------------------ collecting

    private void declare(Object symbol, Span at) {
        if (at == null || symbol == null || made(symbol)) return;
        declarations.putIfAbsent(symbol, at);
        occurrences.add(new Occurrence(at, symbol, true));
    }

    /** Each capture of a closure, to the variable it copies: a name in the closure names that variable. */
    private final Map<LocalVar, LocalVar> captureOf = new HashMap<>();

    private void use(Object symbol, Span at) {
        if (at == null || symbol == null || at.file() == null || made(symbol)) return;
        while (symbol instanceof LocalVar v && captureOf.containsKey(v)) symbol = captureOf.get(v);
        symbol = canonical(symbol);
        occurrences.add(new Occurrence(at, symbol, false));
    }

    /**
     * Whether a symbol is one the checker made rather than a name written in the source: the variable a `for _` or a
     * `for (a, b)` loop takes each element into, `$item...`, or a closure. It has no name to go to or rename.
     */
    private static boolean made(Object symbol) {
        return symbol instanceof LocalVar v && v.name.startsWith("$") || symbol instanceof FnDecl f && f.closure != null;
    }

    /** The functions of each file, by name: what a name passed as a function value names. */
    private final Map<Source, Map<String, FnDecl>> functions = new HashMap<>();

    /** Each variant as declared, by where it is declared: an instance of a generic enum has copies of them. */
    private final Map<Place, Variant> variantsAt = new HashMap<>();

    private Object canonical(Object symbol) {
        if (symbol instanceof Variant v) {
            Variant declared = v.span == null ? null : variantsAt.get(key(v.span));
            return declared != null ? declared : v;
        }
        if (symbol instanceof FnDecl f) {
            while (f.origin != null) f = f.origin;
            return f;
        }
        // An instance of a generic struct or enum stands for the declaration it is made from; other items are their own.
        if (symbol instanceof StructDecl || symbol instanceof EnumDecl) return Ast.origin((Item) symbol);
        return symbol;
    }

    private void collect(Program program) {
        for (Item item : program.items) {
            if (item.builtin || item.span == null || item.span.file() == null) continue;
            switch (item) {
                case FnDecl f -> declare(f, f.nameSpan);
                case StructDecl s -> {
                    declare(s, word(s.span, s.name, 0));
                    for (Field f : s.fields) declare(f, word(f.span, f.name, 0));
                }
                case EnumDecl e -> {
                    declare(e, word(e.span, e.name, 0));
                    for (Variant v : e.variants) {
                        declare(v, word(v.span, v.name, 0));
                        if (v.span != null) variantsAt.putIfAbsent(key(v.span), v);
                    }
                }
                case ConstDecl c -> {
                    if (c.defaultOf == null && c.fieldOf == null) declare(c, word(c.span, c.name, 0));
                }
                case TypeAlias a -> declare(a, word(a.span, a.name, 0));
                case InterfaceDecl i -> {
                    declare(i, i.span);
                    for (FnDecl op : i.ops) declare(op, op.nameSpan);
                }
                default -> { }
            }
        }
        Map<String, List<Item>> types = new HashMap<>();
        for (Item item : program.items) {
            if (item instanceof StructDecl || item instanceof EnumDecl || item instanceof TypeAlias) {
                types.computeIfAbsent(item.name, k -> new ArrayList<>()).add(item);
            }
        }
        for (Item item : program.items) {
            if (item instanceof FnDecl f && f.closure == null && f.origin == null && !f.builtin && f.span != null && f.span.file() != null) {
                functions.computeIfAbsent(f.span.file(), k -> new HashMap<>()).putIfAbsent(f.name, f);
            }
        }
        Walker w = new Walker(types);
        for (Item item : program.items) {
            if (item.builtin || item.span == null || item.span.file() == null) continue;
            switch (item) {
                // A closure is indexed where it is written.
                case FnDecl f when f.closure != null -> { }
                case FnDecl f -> {
                    for (int i = 0; i < f.boundSpans.size() && i < f.boundIfaces.size(); i++) {
                        for (int j = 0; j < f.bounds.get(i).size(); j++) {
                            for (InterfaceDecl d : f.boundIfaces.get(i)) {
                                if (d.name.equals(f.bounds.get(i).get(j))) use(d, f.boundSpans.get(i).get(j));
                            }
                        }
                    }
                    for (int i = 0; i < f.params.size(); i++) {
                        Param p = f.params.get(i);
                        if (i < f.paramVars.size()) declare(f.paramVars.get(i), p.span());
                        w.type(p.typeRef());
                        w.expr(p.def());
                    }
                    w.type(f.retRef);
                    for (Expr e : f.requires) w.expr(e);
                    for (Expr e : f.ensures) w.expr(e);
                    for (Expr e : f.limits) {
                        // limit sum(cents) <= N: `cents` names a parameter of the host fn, which the checker reads by name.
                        if (e instanceof Binary b && b.left instanceof Call c && c.name.equals("sum") && c.args.size() == 1
                            && c.args.get(0).expr() instanceof Name n && n.local == null) {
                            for (LocalVar v : f.paramVars) if (v.name.equals(n.name)) use(v, n.span);
                        }
                        w.expr(e);
                    }
                    if (f.uses != null) {
                        for (UsedFn u : f.uses) {
                            for (FnDecl h : f.usesFns) {
                                if (h.name.equals(u.name())) use(canonical(h), word(u.span(), u.name(), u.qualifier() == null ? 0 : u.qualifier().length() + 1));
                            }
                        }
                    }
                    if (!f.host) w.block(f.body);
                }
                case TestDecl t -> {
                    for (HostBinding b : t.bindings) {
                        for (Map.Entry<FnDecl, FnDecl> e : t.hosts.entrySet()) {
                            if (e.getKey().name.equals(b.host())) {
                                use(canonical(e.getKey()), b.hostSpan());
                                use(canonical(e.getValue()), b.fnSpan());
                            }
                        }
                    }
                    w.block(t.body);
                }
                case StructDecl s -> {
                    for (Field f : s.fields) {
                        w.type(f.typeRef);
                        w.expr(f.def);
                    }
                }
                case EnumDecl e -> {
                    for (Variant v : e.variants) for (TypeRef r : v.payloadRefs) w.type(r);
                }
                case ConstDecl c -> {
                    if (c.defaultOf == null && c.fieldOf == null) {
                        w.type(c.typeRef);
                        w.expr(c.init);
                    }
                }
                case TypeAlias a -> w.type(a.typeRef);
                case InterfaceDecl i -> {
                    for (FnDecl op : i.ops) {
                        for (int k = 0; k < op.params.size() && k < op.paramVars.size(); k++) {
                            declare(op.paramVars.get(k), op.params.get(k).span());
                            w.type(op.params.get(k).typeRef());
                        }
                        w.type(op.retRef);
                    }
                }
                case ImplDecl d -> {
                    if (d.iface != null) {
                        use(d.iface, d.span);
                        for (ImplBinding b : d.bindings) {
                            FnDecl op = d.iface.op(b.op());
                            if (op == null) continue;
                            use(op, b.opSpan());
                            FnDecl fn = d.fns.get(op);
                            if (fn != null) use(canonical(fn), b.fnSpan());
                        }
                    }
                    w.type(d.forRef);
                }
                default -> { }
            }
        }
    }

    /**
     * The span of the whole word {@code name} in the source at or after {@code s}, skipping {@code skip} code points
     * first (a qualifier and its dot): the name within a declaration or an expression that starts before it.
     */
    static Span word(Span s, String name, int skip) {
        if (s == null || s.file() == null) return null;
        Source src = s.file();
        int n = Source.columns(name);
        for (int line = s.line(); line <= Math.min(src.lineCount(), s.line() + 40); line++) {
            int[] cps = src.line(line).codePoints().toArray();
            int from = line == s.line() ? Math.max(0, s.col() - 1 + skip) : 0;
            for (int c = from; c + n <= cps.length; c++) {
                if (!matches(cps, c, name)) continue;
                boolean startOk = c == 0 || !part(cps[c - 1]);
                boolean endOk = c + n == cps.length || !part(cps[c + n]);
                if (startOk && endOk) return new Span(line, c + 1, n, src);
            }
        }
        return null;
    }

    /** The span of {@code name} where {@code s} starts, if the source has exactly that word there; else null. */
    static Span exact(Span s, String name) {
        Span w = word(s, name, 0);
        return w != null && w.line() == s.line() && w.col() == s.col() ? w : null;
    }

    private static boolean matches(int[] cps, int at, String name) {
        int[] want = name.codePoints().toArray();
        for (int i = 0; i < want.length; i++) if (cps[at + i] != want[i]) return false;
        return true;
    }

    private static boolean part(int cp) {
        return Character.isLetterOrDigit(cp) || cp == '_';
    }

    /** Walks the statements, expressions, patterns and types of the program, recording each name it resolves. */
    private final class Walker {
        private final Map<String, List<Item>> types;

        Walker(Map<String, List<Item>> types) {
            this.types = types;
        }

        void block(Block b) {
            if (b == null) return;
            for (Stmt s : b.stmts()) stmt(s);
        }

        void stmt(Stmt s) {
            switch (s) {
                case Let l -> {
                    declare(l.var, l.nameSpan);
                    type(l.typeRef);
                    expr(l.init);
                }
                case Destructure d -> {
                    type(d.typeRef);
                    expr(d.init);
                    pattern(d.pattern);
                    block(d.elseBlock);
                }
                case Assign a -> {
                    expr(a.target);
                    expr(a.value);
                }
                case If i -> {
                    for (Expr c : i.conds) expr(c);
                    for (Block b : i.blocks) block(b);
                    block(i.elseBlock);
                }
                case While w -> {
                    expr(w.cond);
                    if (w.pattern != null) pattern(w.pattern);
                    expr(w.limit);
                    expr(w.guard);
                    block(w.body);
                }
                case For f -> {
                    declare(f.var, f.nameSpan);
                    declare(f.indexVar, f.indexSpan);
                    expr(f.from);
                    expr(f.to);
                    expr(f.step);
                    block(f.body);
                }
                case Match m -> {
                    expr(m.subject);
                    for (Arm a : m.arms) {
                        pattern(a.pattern());
                        expr(a.guard());
                        block(a.body());
                    }
                }
                case Break b -> expr(b.value);
                case Return r -> expr(r.value);
                case Assert a -> expr(a.cond);
                case ExprStmt e -> expr(e.expr);
                case Continue c -> { }
            }
        }

        void pattern(Pattern p) {
            if (p == null) return;
            switch (p) {
                case BindPat b -> declare(b.var, b.span);
                case VariantPat v -> {
                    int skip = v.qualifier == null ? 0 : v.qualifier.length() + 1;
                    Span e = word(v.span, v.enumName, skip);
                    if (v.variant != null) {
                        use(enumOf(v.variant), e);
                        use(v.variant, e == null ? null : word(e, v.variantName, v.enumName.length() + 1));
                    }
                    if (v.args != null) for (Pattern a : v.args) pattern(a);
                }
                case StructPat sp -> {
                    Object decl = sp.decl == null ? null : canonical(sp.decl);
                    use(decl, word(sp.span, sp.name, sp.qualifier == null ? 0 : sp.qualifier.length() + 1));
                    for (int i = 0; i < sp.fields.size(); i++) {
                        if (decl instanceof StructDecl d && sp.fieldIndexes != null && i < sp.fieldIndexes.length) {
                            int k = sp.fieldIndexes[i];
                            if (k >= 0 && k < d.fields.size()) use(d.fields.get(k), sp.fieldSpans.get(i));
                        }
                        pattern(sp.fields.get(i));
                    }
                }
                case TuplePat t -> t.elems.forEach(this::pattern);
                case OrPat o -> o.alts.forEach(this::pattern);
                case ListPat l -> {
                    l.prefix.forEach(this::pattern);
                    l.suffix.forEach(this::pattern);
                }
                default -> { }
            }
        }

        /**
         * `s.f(x)` or `ns.s.f(x)`, which parse as Enum.Variant(...), as the call of the function value in the field f of
         * the variable s: the nodes the checker made for it all have the span of the whole call, so each name is found
         * in its text.
         */
        private void valueCall(VariantCall v) {
            CallValue cv = v.asValueCall;
            if (cv.callee instanceof FieldAccess call) {
                Span holder;
                Span field;
                if (call.target instanceof FieldAccess outer) {
                    Span q = word(v.span, v.qualifier, 0);
                    holder = word(v.span, v.enumName, v.qualifier.length() + 1);
                    if (outer.target instanceof Name n && n.local != null) use(n.local, q);
                    use(fieldOf(outer), holder);
                } else {
                    holder = word(v.span, v.enumName, 0);
                    if (call.target instanceof Name n && n.local != null) use(n.local, holder);
                }
                field = holder == null ? null : word(holder, v.variantName, v.enumName.length() + 1);
                use(fieldOf(call), field);
            }
            args(cv.args);
        }

        /** The field of a struct that {@code f} reads, as declared, or null. */
        private Field fieldOf(FieldAccess f) {
            if (f.fieldIndex < 0 || !(f.target.type instanceof alang.types.Type.StructT st)) return null;
            StructDecl d = (StructDecl) Ast.origin(st.decl());
            return f.fieldIndex < d.fields.size() ? d.fields.get(f.fieldIndex) : null;
        }

        private EnumDecl enumOf(Variant variant) {
            Object v = canonical(variant);
            for (List<Item> items : types.values()) {
                for (Item i : items) if (i instanceof EnumDecl e && e.variants.contains(v)) return e;
            }
            return null;
        }

        /** The struct or enum a type names, as written: the one declared in the type's own file, else the only one. */
        void type(TypeRef r) {
            if (r == null) return;
            switch (r) {
                case NamedRef n -> {
                    List<Item> found = types.get(n.name());
                    Item pick = null;
                    if (found != null) {
                        for (Item i : found) if (n.qualifier() == null && i.span.file() == n.span().file()) pick = i;
                        if (pick == null && found.size() == 1) pick = found.get(0);
                    }
                    if (pick != null) use(pick, word(n.span(), n.name(), n.qualifier() == null ? 0 : n.qualifier().length() + 1));
                    for (TypeRef a : n.args()) type(a);
                }
                // A capacity may name a constant: str[MAX], list[T; MAX].
                case StrRef st -> expr(st.cap());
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
                default -> { }
            }
        }

        void exprs(List<Expr> es) {
            if (es != null) for (Expr e : es) expr(e);
        }

        void args(List<Arg> as) {
            if (as != null) for (Arg a : as) expr(a.expr());
        }

        void expr(Expr e) {
            if (e == null) return;
            switch (e) {
                case Name n -> {
                    if (n.local != null) use(n.local, n.span);
                    else if (n.constant != null) use(canonical(n.constant), n.span);
                    else if (n.function != null) use(canonical(n.function), n.span);
                    // A function passed by its name, any(xs, is_even) or apply(xs, double): the checker gives it to the
                    // call or its instance rather than to the name, which, as names are never shadowed, is the file's function.
                    else if (functions.get(n.span.file()) != null) use(functions.get(n.span.file()).get(n.name), n.span);
                }
                case FieldAccess f -> {
                    if (f.variant != null) {
                        if (f.target instanceof Name t) use(enumOf(f.variant), t.span);
                        use(f.variant, f.nameSpan);
                    } else if (f.constant != null) {
                        use(canonical(f.constant), f.nameSpan);
                    } else if (f.function != null) {
                        use(canonical(f.function), f.nameSpan);
                    } else {
                        expr(f.target);
                        if (f.fieldIndex >= 0 && f.target.type instanceof alang.types.Type.StructT st) {
                            StructDecl d = (StructDecl) Ast.origin(st.decl());
                            if (f.fieldIndex < d.fields.size()) use(d.fields.get(f.fieldIndex), f.nameSpan);
                        }
                    }
                }
                case Ast.Index i -> {
                    expr(i.target);
                    expr(i.index);
                }
                case SliceExpr s -> {
                    expr(s.target);
                    expr(s.from);
                    expr(s.to);
                }
                case Call c -> {
                    if (c.op != null) use(c.op, c.nameSpan);
                    else if (c.fn != null) use(canonical(c.fn), c.nameSpan);
                    else if (c.fnParam != null) use(c.fnParam, c.nameSpan);
                    else if (c.builtin == null && types.get(c.name) != null && !(c.asExpr instanceof StructLit)) {
                        // UserId(5), the conversion to a distinct type: the alias it names.
                        for (Item i : types.get(c.name)) if (i instanceof TypeAlias a && i.span.file() == c.nameSpan.file()) use(a, c.nameSpan);
                    }
                    if (c.variantsOf != null && !c.args.isEmpty()) {
                        Expr a = c.args.get(0).expr();
                        use(canonical(c.variantsOf), a instanceof FieldAccess fa ? fa.nameSpan : a.span);
                        return;
                    }
                    if (c.asExpr != null && !(c.asExpr instanceof StructLit)) expr(c.asExpr);
                    if (c.asExpr instanceof StructLit s) {
                        expr(s);
                        return;
                    }
                    args(c.args);

                }
                case VariantCall v -> {
                    if (v.asCall != null) {
                        expr(v.asCall);
                        return;
                    }
                    if (v.asValueCall != null) {
                        valueCall(v);
                        return;
                    }
                    if (v.variant != null) {
                        int skip = v.qualifier == null ? 0 : v.qualifier.length() + 1;
                        Span en = word(v.span, v.enumName, skip);
                        use(v.enumDecl == null ? enumOf(v.variant) : canonical(v.enumDecl), en);
                        use(v.variant, en == null ? null : word(en, v.variantName, v.enumName.length() + 1));
                    }
                    args(v.args);
                }
                case CallValue c -> {
                    expr(c.callee);
                    args(c.args);
                }
                case StructLit s -> {
                    Object decl = s.decl == null ? null : canonical(s.decl);
                    use(decl, word(s.span, s.name, s.qualifier == null ? 0 : s.qualifier.length() + 1));
                    expr(s.base);
                    for (FieldInit fi : s.fields) {
                        // The checker adds the fields the literal leaves out, from `..base` or the defaults: not written here.
                        if (fi.value() instanceof FieldAccess fa && s.base != null && fa.target == s.base
                            || fi.span() == s.span || fi.span().equals(s.span)) {
                            continue;
                        }
                        if (decl instanceof StructDecl d) {
                            for (Field f : d.fields) if (f.name.equals(fi.name())) use(f, exact(fi.span(), fi.name()));
                        }
                        expr(fi.value());
                    }
                }
                case Convert c -> expr(c.arg);
                case Resize r -> {
                    type(r.targetRef);
                    expr(r.arg);
                }
                case Unary u -> expr(u.operand);
                case Binary b -> {
                    expr(b.left);
                    expr(b.right);
                }
                case Try t -> expr(t.inner);
                case TupleLit t -> exprs(t.elems);
                case ArrayLit a -> exprs(a.elems);
                case Repeat r -> {
                    expr(r.value);
                    expr(r.count);
                }
                case MatchExpr m -> {
                    expr(m.subject);
                    for (ExprArm a : m.arms) {
                        pattern(a.pattern());
                        expr(a.guard());
                        expr(a.value());
                    }
                }
                case LoopExpr l -> {
                    stmt(l.loop);
                    expr(l.otherwise);
                }
                case IfExpr i -> {
                    expr(i.cond);
                    expr(i.then);
                    expr(i.otherwise);
                }
                case Lambda l -> {
                    FnDecl f = l.fn;
                    captureOf.putAll(f.captures);
                    captureOf.putAll(f.boundCaptures);
                    for (int i = 0; i < f.params.size(); i++) {
                        if (i < f.paramVars.size()) declare(f.paramVars.get(i), f.params.get(i).span());
                        type(f.params.get(i).typeRef());
                    }
                    type(f.retRef);
                    block(f.body);
                }
                default -> { }
            }
        }
    }
}
