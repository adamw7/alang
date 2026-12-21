package alang.check;

import alang.ast.*;
import alang.ast.Ast.*;
import alang.diag.*;
import alang.interp.*;
import alang.types.*;
import alang.util.Spelling;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.BiFunction;

/**
 * Semantic analysis: name resolution, type checking, mutability, aliasing, exhaustiveness,
 * definite return, the recursion ban and the static memory bound.
 */
public final class Checker {
    public static final int MAX_SIZE = 1 << 20;

    /**
     * The memory budget the command line applies unless --max-stack says otherwise: 8 MiB, the default
     * thread stack on Linux and macOS. Every entry point's worst-case stack must fit in it (E0402), and
     * so must the constants, which are evaluated while checking (E0405). 0 turns the limit off.
     */
    public static final long DEFAULT_MAX_STACK = 8L << 20;

    final Program program;
    /** The checks of calls of builtins, of statements and match, and of functions as wholes: each a file of its own. */
    private final BuiltinCalls builtins = new BuiltinCalls(this);
    final Statements statements = new Statements(this);
    final Functions functions = new Functions(this);
    final Closures closures = new Closures(this);
    /** Where diagnostics go; while an instance is checked, somewhere else (see {@link #instance}). */
    Diagnostics diags;

    /**
     * The declarations of one kind, by scope and name. A plain name is looked up in the scope of the code being
     * checked ({@link Ctx#scope}); `ns.name` in the scope that ns names (see {@link Program#aliases}).
     */
    final class Table<T extends Item> {
        private final Map<String, T> byKey = new LinkedHashMap<>();

        private String key(int scope, String name) {
            return scope + ":" + name;
        }

        /** The declaration a plain name names here: one of this scope, else a built-in one, seen from every scope. */
        T get(String name) {
            T t = byKey.get(key(ctx.scope, name));
            return t != null ? t : byKey.get(key(BUILTIN_SCOPE, name));
        }

        T in(int scope, String name) {
            return byKey.get(key(scope, name));
        }

        boolean containsKey(String name) {
            return get(name) != null;
        }

        void put(T item) {
            byKey.put(key(item.scope, item.name), item);
        }

        Collection<T> values() {
            return byKey.values();
        }

        /** The names in the current scope. */
        List<String> keySet() {
            List<String> out = new ArrayList<>();
            for (T t : byKey.values()) if (t.scope == ctx.scope || t.scope == BUILTIN_SCOPE) out.add(t.name);
            return out;
        }
    }

    /** The scope of the built-in declarations, Option and Result, which every scope sees. */
    private static final int BUILTIN_SCOPE = -1;

    final Table<StructDecl> structs = new Table<>();
    final Table<EnumDecl> enums = new Table<>();
    final Table<ConstDecl> consts = new Table<>();
    final Table<FnDecl> fns = new Table<>();
    private final Table<TypeAlias> aliases = new Table<>();
    /** The interfaces, the functions they declare (by name, as a function's), and the impls of them. */
    final Table<InterfaceDecl> interfaces = new Table<>();
    final Table<FnDecl> ops = new Table<>();
    final List<ImplDecl> impls = new ArrayList<>();
    /** The aliases whose types are being resolved, to report one that names itself. */
    private final Set<TypeAlias> resolvingAliases = new HashSet<>();

    /** Per-routine checking context; swapped out while checking constants lazily. */
    static final class Ctx {
        /** The scope of the declarations that plain names name here, and the file, whose aliases qualified ones use. */
        int scope;
        alang.diag.Source file;
        Routine routine;
        FnDecl fn;
        final Deque<Map<String, LocalVar>> scopes = new ArrayDeque<>();
        int loopDepth;
        /** The type parameters of the function being checked: type variables as written, types in an instance. */
        Map<String, Type> typeParams = Map.of();
        /** The loops around the statement being checked, innermost first. */
        final Deque<Loop> loops = new ArrayDeque<>();
        /** The variables that a `for x in mut xs` around the statement changes through x: its body cannot use them. */
        final Map<LocalVar, For> lent = new HashMap<>();
        boolean inEnsures;
        /** While a requires or ensures clause is checked, where `?` cannot return. */
        boolean inContract;
        Expr mutCallAllowed;
        /** The statement being checked: where E0215 moves a call with `mut` arguments out to. */
        Stmt stmt;
        /**
         * The expression stored by the let/var, assignment, return or constant being checked, whose type it
         * then takes: split, words, join and replace build a value of that type.
         */
        Expr stored;
        /** The split or words call of the `for` loop being checked, which goes through its pieces one at a time. */
        Call pieces;
        /** The argument of print or append, or the value of pad_left or pad_right, being checked: it is written out as text. */
        Expr text;
        /** While the default value of a parameter is checked: its function, whose parameters it cannot use. */
        FnDecl defaultOf;
        /** While a closure is checked: the context it is written in, whose variables it may read (a copy of each). */
        Ctx outer;
    }

    /**
     * Whether the code being checked is that of a function as written that takes any capacity, type or function, which
     * runs only as its instances; also in a closure written there.
     */
    boolean asWritten() {
        for (Ctx c = ctx; c != null; c = c.outer) if (c.fn != null && c.fn.generic()) return true;
        return false;
    }

    Ctx ctx = new Ctx();

    /** The loop that declares each `for` variable, and every match binding: E0205 hints differ for them. */
    final Map<LocalVar, For> loopVars = new HashMap<>();
    final Set<LocalVar> matchBindings = new HashSet<>();
    /** The captures of closures: a copy of a variable around the closure, which it cannot change. */
    final Set<LocalVar> captured = new HashSet<>();
    /** What each let/var was initialized with: E0205 says when a variable is a copy of another's element or field. */
    final Map<LocalVar, Expr> letInits = new HashMap<>();

    /** The memory budget in bytes (0: none), and the bytes of the constants evaluated so far. */
    private final long maxStack;
    private long staticBytes;

    private Checker(Program program, Diagnostics diags, long maxStack) {
        this.program = program;
        this.diags = diags;
        this.maxStack = maxStack;
    }

    /** Checks the program; {@code maxStack} is the memory budget in bytes, 0 for none. */
    public static CheckResult check(Program program, Diagnostics diags, long maxStack) {
        Checker c = new Checker(program, diags, maxStack);
        return c.run();
    }

    private CheckResult run() {
        for (Item item : program.items) {
            item.scope = item.builtin ? BUILTIN_SCOPE : item.span.file() == null ? 0 : program.scopes.getOrDefault(item.span.file(), 0);
        }
        collect();
        for (StructDecl s : structs.values()) ensureStruct(s);
        for (EnumDecl e : enums.values()) ensureEnum(e);
        // An alias that no code uses is still checked: what it names must be a type.
        for (TypeAlias a : aliases.values()) {
            if (a.distinct && !a.generics.params.isEmpty()) {
                diags.error(Code.E0220, a.span, "distinct type `" + a.name + "` cannot have type parameters",
                    "declare one distinct type for each base: type " + a.name + " = distinct i64;");
                continue;
            }
            if (!a.generics.params.isEmpty()) continue;
            enterScope(a);
            aliased(a, new NamedRef(a.span, a.name, null));
        }
        boolean recursiveTypes = checkRecursiveTypes();
        for (ConstDecl c : consts.values()) ensureConst(c);
        for (FnDecl f : fns.values()) functions.signature(f);
        for (FnDecl op : ops.values()) functions.opSignature(op);
        for (ImplDecl i : impls) functions.impl(i);
        functions.untrustedSources();
        Set<FnDecl> failed = new HashSet<>();
        for (Item item : program.items) {
            int before = diags.errorCount();
            enterScope(item);
            if (item instanceof FnDecl f && fns.get(f.name) == f) functions.body(f);
            if (item instanceof TestDecl t) functions.testBody(t);
            if (item instanceof FnDecl f && diags.errorCount() != before) failed.add(f);
        }
        checkInstances(failed);
        // The default values of parameters are constants of the program: the C backend and the memory bound count them.
        program.items.addAll(defaultValues);
        // So are the closures: each is compiled, and runs, as a function of its own.
        program.items.addAll(closures.made);
        functions.dynamicCallees();
        boolean recursion = functions.checkRecursion();
        if (!recursion && !diags.hasErrors()) recursion = functions.checkInstanceRecursion();
        // Constants computed by functions: only now are the functions checked, and known not to recurse.
        if (!diags.hasErrors() && !recursiveTypes && !recursion) {
            for (ConstDecl c : consts.values()) if (c.computed) compute(c, new HashSet<>());
        }
        MemoryReport memory = null;
        StepBound steps = null;
        if (!diags.hasErrors() && !recursiveTypes && !recursion) {
            // Only on a program without recursion, whose every call and name the checker has resolved (SPEC §10.3).
            Taint.check(program, diags);
            Capabilities.check(program, diags);
            // Only on a program whose types and constants are all known: an operation that traps on every run is an error.
            SureTraps.check(program, diags, this::exprText);
            // Only now: in a program with errors, a name can look unused because the code using it failed to check.
            Uses.warnUnused(program, diags, this::exprText);
            Lints.check(program, diags, this::exprText);
            memory = MemoryReport.compute(program);
            steps = StepBound.compute(program, this::exprText);
            if (maxStack > 0) {
                for (MemoryReport.Entry e : memory.roots) {
                    if (e.stackBytes() > maxStack) {
                        diags.error(Code.E0402, e.routine().span,
                            e.label() + " needs up to " + e.stackBytes() + " bytes of stack, more than the budget of "
                                + maxStack + " bytes",
                            "reduce array/list/str capacities, or pass large values as `mut` parameters; "
                                + "`alang check --memory` shows where the bytes go, and --max-stack sets the budget");
                    }
                }
            }
        }
        return new CheckResult(program, memory, steps, this::checkExpression);
    }

    /** See {@link Expressions#check}. */
    private Routine checkExpression(Expr e, Routine routine, List<LocalVar> visible, Diagnostics into) {
        Ctx savedCtx = ctx;
        Diagnostics savedDiags = diags;
        diags = into;
        try {
            // A frame of its own, so that a name a match in the expression binds gets a new slot, and the routine's
            // own frame stays as it is.
            TestDecl frame = new TestDecl(routine.span, "debugger", new Block(routine.span, List.of()));
            frame.scope = routine.scope;
            frame.locals.addAll(routine.locals);
            ctx = new Ctx();
            enterScope(routine);
            ctx.routine = frame;
            if (routine instanceof FnDecl f) ctx.typeParams = typeParamsOf(f);
            Map<String, LocalVar> scope = new HashMap<>();
            for (LocalVar v : visible) scope.put(v.name, v);
            ctx.scopes.push(scope);
            int before = diags.errorCount();
            expr(e, null);
            if (diags.errorCount() == before && e.type instanceof Type.Void) {
                diags.error(Code.E0201, e.span, "this has no value: the function returns nothing", "print an expression that has a value");
            }
            // A generic function the expression calls with types the program never does is checked now.
            checkInstances(new HashSet<>());
            return diags.errorCount() == before ? frame : null;
        } finally {
            ctx = savedCtx;
            diags = savedDiags;
        }
    }

    // =================================================================== declarations

    private void collect() {
        Set<String> testNames = new HashSet<>();
        for (Item item : program.items) {
            enterScope(item);
            switch (item) {
                case StructDecl s -> {
                    if (!declareType(s, structs)) break;
                    if (s.generics.generic()) s.generics.instantiate = args -> instantiate(s, args);
                    Set<String> seen = new HashSet<>();
                    for (Field f : s.fields) if (!seen.add(f.name)) duplicate(f.span, "field", f.name);
                }
                case EnumDecl e -> {
                    if (!declareType(e, enums)) break;
                    if (e.generics.generic()) e.generics.instantiate = args -> instantiate(e, args);
                    Set<String> seen = new HashSet<>();
                    for (Variant v : e.variants) if (!seen.add(v.name)) duplicate(v.span, "variant", v.name);
                }
                case ConstDecl c -> {
                    if (consts.containsKey(c.name)) duplicate(c.span, "constant", c.name, consts.get(c.name).span);
                    else consts.put(c);
                }
                case TypeAlias a -> declareType(a, aliases);
                case FnDecl f -> {
                    Builtin b = Builtin.byName(f.name);
                    if (b != null) {
                        diags.error(Code.E0108, f.nameSpan, "`" + f.name + "` is a builtin function and cannot be redefined",
                            b.group == Builtin.Group.CORE ? "choose a different name, e.g. my_" + f.name
                                : "the standard library has " + b.signature + "; call it, or choose a different name, e.g. my_" + f.name);
                    } else if (fns.containsKey(f.name)) {
                        duplicate(f.nameSpan, "function", f.name, fns.get(f.name).nameSpan);
                    } else {
                        fns.put(f);
                    }
                }
                case TestDecl t -> {
                    if (!testNames.add(t.name)) duplicate(t.span, "test", "\"" + t.name + "\"");
                }
                case InterfaceDecl i -> {
                    if (typeExists(i.name) || interfaces.containsKey(i.name)) {
                        duplicate(i.span, "interface", i.name);
                        break;
                    }
                    interfaces.put(i);
                    for (FnDecl op : i.ops) {
                        op.scope = i.scope;
                        if (Builtin.byName(op.name) != null) {
                            diags.error(Code.E0108, op.nameSpan, "`" + op.name + "` is a builtin function and cannot be redefined",
                                "choose a different name, e.g. my_" + op.name);
                        } else if (ops.containsKey(op.name)) {
                            duplicate(op.nameSpan, "function", op.name, ops.get(op.name).nameSpan);
                        } else {
                            ops.put(op);
                        }
                    }
                }
                case ImplDecl i -> impls.add(i);
            }
        }
        for (FnDecl op : ops.values()) {
            enterScope(op);
            if (fns.containsKey(op.name)) duplicate(op.nameSpan, "function", op.name, fns.get(op.name).nameSpan);
            else if (typeExists(op.name) || consts.containsKey(op.name)) {
                diags.error(Code.E0104, op.nameSpan, "function `" + op.name + "` has the same name as a type or constant",
                    "names are unique across functions, types and constants; rename one of them");
            }
        }
        for (InterfaceDecl i : interfaces.values()) {
            enterScope(i);
            if (consts.containsKey(i.name)) diags.error(Code.E0104, i.span, "interface `" + i.name + "` has the same name as a constant");
        }
        for (ConstDecl c : consts.values()) {
            enterScope(c);
            if (typeExists(c.name)) diags.error(Code.E0104, c.span, "constant `" + c.name + "` has the same name as a type");
        }
        // Items share one namespace (SPEC §3), even where the syntax would tell them apart: Color() and Color.Red.
        for (FnDecl f : fns.values()) {
            enterScope(f);
            String clash = structs.containsKey(f.name) ? "a struct" : enums.containsKey(f.name) ? "an enum"
                : aliases.containsKey(f.name) ? "a type" : null;
            if (clash != null) sameName(f, clash);
            if (consts.containsKey(f.name)) sameName(f, "a constant");
        }
    }

    /** Reports an error in an expression, whose type is then {@link Type#ERROR}. */
    Type error(Code code, Span at, String message) {
        return error(code, at, message, null);
    }

    Type error(Code code, Span at, String message, String hint) {
        diags.error(code, at, message, hint);
        return Type.ERROR;
    }

    /** Reports an error about a value of type t, unless t is {@link Type#ERROR}, whose cause was reported already. */
    void unlessError(Type t, Code code, Span at, String message, String hint) {
        if (!Type.isError(t)) diags.error(code, at, message, hint);
    }

    /**
     * Reports an error about a value of type t unless {@code ok}, or t is {@link Type#ERROR}. For the checks of a call's
     * arguments, which can build the message beforehand.
     */
    void require(boolean ok, Type t, Code code, Span at, String message) {
        require(ok, t, code, at, message, null);
    }

    void require(boolean ok, Type t, Code code, Span at, String message, String hint) {
        if (!ok) unlessError(t, code, at, message, hint);
    }

    private void sameName(FnDecl f, String what) {
        diags.error(Code.E0104, f.nameSpan, "function `" + f.name + "` has the same name as " + what,
            what.equals("a struct") ? "struct literals and calls share syntax; rename one of them"
                : "names are unique across functions, types and constants; rename one of them");
    }

    /** Adds a struct, enum or alias to its table unless its name is taken (reported); whether it is a new type. */
    private <T extends Item> boolean declareType(T item, Table<T> table) {
        if (builtinType(item.name, item.span)) return false;
        if (typeExists(item.name)) duplicate(item.span, "type", item.name, typeSpan(item.name));
        else table.put(item);
        return true;
    }

    /** E0108 for a declaration of a program with the name of a built-in type; whether it is one. */
    private boolean builtinType(String name, Span at) {
        Item b = structs.get(name) != null ? structs.get(name) : enums.get(name);
        if (b == null || !b.builtin || at.file() != null && b.span.file() == at.file()) return false;
        diags.error(Code.E0108, at, "`" + name + "` is a built-in type and cannot be redefined",
            name.equals("Secret") ? "use it: seal(x) makes a Secret<T>, which the program can pass on but not see; or choose "
                + "another name" : "use it: Option<T> is Option.None or Option.Some(value), Result<T, E> is Result.Ok(value) or "
                + "Result.Err(error); or choose another name");
        return true;
    }

    /**
     * E0109 when {@code d} is private (`priv`) to a file other than the one being checked, where {@code at} uses it; a
     * declaration of a generic struct or function is the one its instances are made from.
     */
    void visible(Item d, Span at) {
        if (d == null || !d.priv || d.span.file() == ctx.file) return;
        String file = d.span.file() == null ? "the main file" : d.span.file().path;
        diags.error(Code.E0109, at, "`" + d.name + "` is private to " + file,
            "only " + file + " can use it: use what the file offers to others, or remove `priv` from its declaration if "
                + "it is meant for other files too");
    }

    /** Plain names in {@code item}'s code are those of its scope, qualified ones the aliases of its file. */
    void enterScope(Item item) {
        ctx.scope = item.scope;
        ctx.file = item.span.file();
    }

    /** The scope that `alias.` names in the file being checked, or null if it is no alias there. */
    Integer aliasScope(String alias) {
        Map<String, Integer> m = ctx.file == null ? null : program.aliases.get(ctx.file);
        return m == null ? null : m.get(alias);
    }

    /**
     * The scope that the qualifier of `ns.name` names, or null after reporting that ns names no import of this file.
     */
    Integer qualifierScope(String alias, Span at) {
        Integer s = aliasScope(alias);
        if (s == null) {
            Map<String, Integer> m = ctx.file == null ? null : program.aliases.get(ctx.file);
            diags.error(Code.E0101, at, "`" + alias + "` names no import of this file",
                m == null || m.isEmpty() ? "import a file under a name to use its declarations as " + alias
                    + ".name: import \"lib.al\" as " + alias + ";" : didYouMean(alias, m.keySet()));
        }
        return s;
    }

    boolean typeExists(String name) {
        return structs.containsKey(name) || enums.containsKey(name) || aliases.containsKey(name);
    }

    void duplicate(Span span, String what, String name) {
        duplicate(span, what, name, null);
    }

    /** A duplicate of the declaration at {@code first}; the message names its file when that is another one. */
    void duplicate(Span span, String what, String name, Span first) {
        String also = first == null || first.file() == span.file() || first.file() == null ? ""
            : ": " + first.file().path + " declares it too, at line " + first.line();
        diags.error(Code.E0104, span, "duplicate " + what + " `" + name + "`" + also, "rename or remove one of the declarations");
    }

    private Span typeSpan(String name) {
        return structs.containsKey(name) ? structs.get(name).span : enums.containsKey(name) ? enums.get(name).span : aliases.get(name).span;
    }

    private void ensureStruct(StructDecl s) {
        if (s.state != State.NEW) return;
        s.state = State.IN_PROGRESS;
        Ctx saved = enterTopLevel(s);
        ctx.typeParams = declTypeParams(s);
        for (Field f : s.fields) f.type = resolveType(f.typeRef);
        unusedTypeParams(s, s.fields.stream().map(f -> f.type).toList(), "field");
        ctx = saved;
        s.state = State.DONE;
        fieldDefaults(s);
    }

    /**
     * The default values of a struct's fields, `retries: i64 = 3`: each a constant of the field's type, which a struct
     * value that leaves the field out takes. A field whose type mentions a type parameter has none.
     */
    private void fieldDefaults(StructDecl s) {
        for (Field f : s.fields) {
            if (f.def == null) continue;
            if (Type.hasTypeVar(f.type)) {
                diags.error(Code.E0218, f.def.span, "field `" + f.name + "` has a type that each use of `" + s.name
                    + "` fixes (" + f.type + "), so it has no default value", "remove ` = " + exprText(f.def) + "`");
                continue;
            }
            ConstDecl c = new ConstDecl(f.def.span, f.name, f.typeRef, f.def);
            c.fieldOf = s;
            c.scope = s.scope;
            if (Type.isError(f.type)) c.state = State.DONE;
            else ensureConst(c);
            f.defConst = c;
            defaultValues.add(c);
        }
    }

    private void ensureEnum(EnumDecl e) {
        if (e.state != State.NEW) return;
        e.state = State.IN_PROGRESS;
        Ctx saved = enterTopLevel(e);
        ctx.typeParams = declTypeParams(e);
        List<Type> all = new ArrayList<>();
        for (Variant v : e.variants) {
            v.payload.clear();
            for (TypeRef r : v.payloadRefs) v.payload.add(resolveType(r));
            all.addAll(v.payload);
        }
        unusedTypeParams(e, all, "payload");
        ctx = saved;
        e.state = State.DONE;
    }

    /** The type parameters of a struct or enum as type variables, by name; their names are distinct, and no type's. */
    private Map<String, Type> declTypeParams(Item d) {
        Generics g = Ast.generics(d);
        Map<String, Type> m = new HashMap<>();
        for (int i = 0; i < g.params.size(); i++) {
            String t = g.params.get(i);
            typeParamName(t, g.paramSpans.get(i), m.containsKey(t));
            m.put(t, new Type.TypeVar(t, i, d));
        }
        return m;
    }

    /** Reports a type parameter named as one before it, or as a type. */
    void typeParamName(String t, Span at, boolean duplicate) {
        if (duplicate) diags.error(Code.E0105, at, "duplicate type parameter `" + t + "`");
        else if (typeExists(t) || PrimKind.byName(t) != null) {
            diags.error(Code.E0105, at, "type parameter `" + t + "` has the name of a type", "use a name of its own, such as T");
        }
    }

    /** E0216 for a type parameter that no field or payload has: a value could never say what it stands for. */
    private void unusedTypeParams(Item d, List<Type> types, String what) {
        Generics g = Ast.generics(d);
        for (int i = 0; i < g.params.size(); i++) {
            Type v = new Type.TypeVar(g.params.get(i), i, d);
            if (types.stream().noneMatch(t -> Functions.mentionsType(t, v))) {
                diags.error(Code.E0216, g.paramSpans.get(i), "type parameter `" + g.params.get(i) + "` is in no " + what + "'s type",
                    "use it in one, as in struct Pair<A, B> { first: A, second: B }, or remove it");
            }
        }
    }

    /** The declarations that a type of their own was found to contain while their instances were made (E0403, once). */
    private final Set<Item> selfContaining = new HashSet<>();

    /**
     * The instance of {@code d}, a struct or enum with type parameters, for the types {@code args}: made once, with
     * those types in place of the parameters in its fields or payloads, and an ordinary declaration from then on.
     * Null after reporting that d would contain itself: its fields name it while they are resolved.
     */
    Item instantiate(Item d, List<Type> args) {
        Generics g = Ast.generics(d);
        List<Type> key = List.copyOf(args);
        Item made = g.instances.get(key);
        if (made != null) return made;
        State st = d instanceof StructDecl sd ? sd.state : ((EnumDecl) d).state;
        if (st == State.IN_PROGRESS) {
            if (selfContaining.add(d)) {
                diags.error(Code.E0403, d.span, (d instanceof StructDecl ? "struct" : "enum") + " `" + d.name
                    + "` contains itself and would have infinite size",
                    "store related items in a fixed-capacity list and refer to them by index");
            }
            return null;
        }
        if (d instanceof StructDecl sd) ensureStruct(sd);
        else ensureEnum((EnumDecl) d);
        Map<Integer, Type> types = new HashMap<>();
        for (int i = 0; i < key.size(); i++) types.put(i, key.get(i));
        Generics ig = new Generics(g.params, g.paramSpans);
        ig.origin = d;
        ig.args = key;
        if (d instanceof StructDecl sd) {
            List<Field> fields = new ArrayList<>();
            for (Field f : sd.fields) {
                Field c = new Field(f.span, f.name, f.typeRef);
                c.doc = f.doc;
                c.def = f.def;
                c.defConst = f.defConst;
                c.type = Type.substituteTypes(f.type, sd, types);
                fields.add(c);
            }
            StructDecl inst = new StructDecl(sd.span, sd.name, fields, ig);
            inst.state = State.DONE;
            made = inst;
        } else {
            EnumDecl ed = (EnumDecl) d;
            List<Variant> variants = new ArrayList<>();
            for (Variant v : ed.variants) {
                Variant c = new Variant(v.span, v.name, v.index, v.payloadRefs);
                c.doc = v.doc;
                for (Type p : v.payload) c.payload.add(Type.substituteTypes(p, ed, types));
                variants.add(c);
            }
            EnumDecl inst = new EnumDecl(ed.span, ed.name, variants, ig);
            inst.state = State.DONE;
            made = inst;
        }
        made.scope = d.scope;
        made.doc = d.doc;
        made.builtin = d.builtin;
        g.instances.put(key, made);
        return made;
    }

    /** The type a struct or enum declaration is. */
    static Type typeOf(Item d) {
        return d instanceof StructDecl s ? new Type.StructT(s) : new Type.EnumT((EnumDecl) d);
    }

    /**
     * The type `Name` or `Name<A, B>` names: a struct or enum without type parameters, or the instance of one with
     * them for the given type arguments, one per parameter.
     */
    private Type named(Item d, NamedRef n) {
        visible(Ast.origin(d), n.span());
        Generics g = Ast.generics(d);
        String kind = d instanceof StructDecl ? "struct" : "enum";
        if (g.params.isEmpty()) {
            if (!n.args().isEmpty()) {
                return error(Code.E0103, n.span(), kind + " `" + d.name + "` has no type parameters", "write " + d.name);
            }
            return typeOf(d);
        }
        String example = d.name + "<" + String.join(", ", g.params) + ">";
        if (n.args().size() != g.params.size()) {
            for (TypeRef a : n.args()) resolveType(a);
            return error(Code.E0103, n.span(), n.args().isEmpty()
                    ? kind + " `" + d.name + "` needs its type arguments: " + example
                    : kind + " `" + d.name + "` takes " + g.params.size() + " type argument(s) but " + n.args().size() + " were given",
                "write a type for each parameter, as in " + d.name + "<" + String.join(", ", java.util.Collections.nCopies(g.params.size(), "i64"))
                    + ">");
        }
        List<Type> args = new ArrayList<>();
        boolean bad = false;
        for (TypeRef a : n.args()) {
            Type t = resolveType(a);
            if (Type.hasAnyCapacity(t)) {
                diags.error(Code.E0217, a.span(), "a type argument has constant capacities, not `_`",
                    "write the most it holds, e.g. " + t.toString().replace("_", t instanceof Type.Str ? "64" : "16"));
                bad = true;
            }
            bad |= Type.isError(t);
            args.add(t);
        }
        if (bad) return Type.ERROR;
        Item inst = instantiate(d, args);
        return inst == null ? Type.ERROR : typeOf(inst);
    }

    private Ctx enterTopLevel(Item item) {
        Ctx saved = ctx;
        ctx = new Ctx();
        enterScope(item);
        return saved;
    }

    void ensureConst(ConstDecl c) {
        if (c.state == State.DONE) return;
        if (c.state == State.IN_PROGRESS) {
            diags.error(Code.E0209, c.span, Functions.constLabel(c) + " depends on itself");
            return;
        }
        c.state = State.IN_PROGRESS;
        Ctx saved = enterTopLevel(c);
        ctx.defaultOf = c.defaultOf;
        // Count errors from the declared type too: a constant whose type is unknown must not get a
        // value, or constants computed from it would be evaluated with an error type.
        int before = diags.errorCount();
        c.type = resolveType(c.typeRef);
        ctx.stored = c.init;
        ConstDecl outer = computing;
        computing = c;
        Type t = expr(c.init, c.type);
        computing = outer;
        ctx.stored = null;
        requireAssignable(c.init, t, c.type);
        // An error-typed initializer (e.g. one using a constant that already failed) was reported
        // where it went wrong; skip evaluation without piling on another diagnostic.
        if (diags.errorCount() == before && !Type.isError(t)) {
            boolean isDefault = c.defaultOf != null || c.fieldOf != null;
            if (!isDefault && !isConst(c.init) && isConst(c.init, true)) {
                // It calls functions of the program, which are checked later: it is evaluated after them (run()).
                c.computed = true;
            } else if (!isConst(c.init)) {
                diags.error(Code.E0209, c.init.span, (isDefault ? "" : "the value of ") + Functions.constLabel(c)
                        + " is not a constant expression",
                    isDefault ? "a default value is a constant: it may use literals, other constants, operators, conversions and "
                        + "the builtins that only compute (such as len, pow or split), but not other function calls"
                        + (c.defaultOf == null ? "" : " or parameters")
                        : "constants may use literals, other constants, operators, conversions, the builtins that only "
                            + "compute (such as len, pow or split) and calls of the program's functions with constant "
                            + "arguments, but not host fns, variables or loops");
            } else if (withinBudget(c)) {
                c.value = evalConst(c.init);
            }
        }
        // A constant without a value is error-typed, so its uses (other constants, array sizes)
        // stay quiet instead of each reporting a follow-on error.
        if (c.value == null && !c.computed) c.type = Type.ERROR;
        ctx = saved;
        c.state = State.DONE;
    }

    /**
     * Constants are evaluated now, in this process, so their size is checked first: a constant such as
     * [[0; 1048576]; 1048576] would otherwise exhaust the memory of the checker itself.
     */
    private boolean withinBudget(ConstDecl c) {
        long size = Layout.size(c.type);
        long need = Layout.add(staticBytes, Layout.add(size, Temporaries.expr(c.init)));
        if (maxStack > 0 && need > maxStack) {
            diags.error(Code.E0405, c.span, Functions.constLabel(c) + " needs up to " + need
                    + " bytes, counting the constants before it and the values its initializer builds; the budget is "
                    + maxStack + " bytes",
                "make the constant smaller, or build the data at run time in a function; --max-stack sets the budget");
            return false;
        }
        staticBytes = Layout.add(staticBytes, size);
        return true;
    }

    /** The steps a constant computed by functions may take, as many as a tool's call by default (SPEC §10). */
    static final long COMPUTE_STEPS = 100_000_000L;
    /** The constant whose initializer is being checked, which records the functions it calls; null in code. */
    private ConstDecl computing;
    private final Set<ConstDecl> computeFailed = new HashSet<>();

    /**
     * Evaluates the constant {@code c} computed by functions, and first each such constant its evaluation reads (found
     * as it reads them); {@code active} holds those being evaluated, to find a constant that depends on itself. Whether
     * it has a value.
     */
    private boolean compute(ConstDecl c, Set<ConstDecl> active) {
        if (c.value != null) return true;
        if (computeFailed.contains(c)) return false;
        if (!active.add(c)) {
            diags.error(Code.E0209, c.span, Functions.constLabel(c) + " depends on itself, through the functions that compute it",
                "compute it from constants that do not need it");
            computeFailed.add(c);
            return false;
        }
        try {
            if (!withinBudget(c)) {
                computeFailed.add(c);
                return false;
            }
            while (true) {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                try {
                    Object v = Interpreter.evalComputed(c.init, COMPUTE_STEPS, out);
                    if (out.size() > 0) {
                        diags.error(Code.E0209, c.init.span, "computing " + Functions.constLabel(c) + " prints",
                            "a constant is computed when the program is checked, where nothing is shown: remove the print, "
                                + "or compute the value at run time in a function");
                        computeFailed.add(c);
                        return false;
                    }
                    c.value = v;
                    return true;
                } catch (Interpreter.Pending p) {
                    // It reads a constant computed by functions that has no value yet: that one first, then this again.
                    if (!compute(p.constant, active)) {
                        computeFailed.add(c);
                        return false;
                    }
                } catch (Trap t) {
                    diags.error(Code.E0209, c.init.span, t.code == Code.R0015
                            ? "computing " + Functions.constLabel(c) + " calls a host fn, which only a running program can ask"
                            : "computing " + Functions.constLabel(c) + " failed: " + t.getMessage(),
                        t.code == Code.R0015 ? "call the host fn at run time, in the function that needs its answer"
                            : "a constant is computed when the program is checked, within " + COMPUTE_STEPS
                                + " steps; a trap there is an error of the program");
                    computeFailed.add(c);
                    return false;
                }
            }
        } finally {
            active.remove(c);
        }
    }

    Object evalConst(Expr e) {
        try {
            return Interpreter.evalConst(e);
        } catch (Trap t) {
            diags.error(Code.E0209, e.span, "constant evaluation failed: " + t.getMessage());
            return null;
        }
    }

    // =================================================================== types

    /** Each of the types, resolved in order. */
    private List<Type> resolveTypes(List<TypeRef> refs) {
        List<Type> out = new ArrayList<>();
        for (TypeRef r : refs) out.add(resolveType(r));
        return out;
    }

    /** E0203 or E0801 unless the keys of a map or values of a set, of type t, can be kept in order; whether they can. */
    private boolean orderable(Type t, Span at, String what, String fnHint, String secretHint) {
        if (hasFunction(t)) {
            diags.error(Code.E0203, at, what + " are kept in order, and functions have no order", fnHint);
        } else if (Type.holdsSecret(t)) {
            diags.error(Code.E0801, at, what + " are kept in order, which would reveal the order of the secrets in " + t, secretHint);
        } else {
            return true;
        }
        return false;
    }

    /** The list, array, set or deque type {@code make} builds of elements elem and the size {@code cap} gives, or ERROR. */
    private Type sized(Type elem, Expr cap, Span span, String open, String what, BiFunction<Type, Integer, Type> make) {
        int n = functions.capacity(cap, span, open + elem + "; _]", what);
        return n == BAD_SIZE || Type.isError(elem) ? Type.ERROR : make.apply(elem, n);
    }

    Type resolveType(TypeRef ref) {
        return switch (ref) {
            case PrimRef p -> Type.prim(p.kind());
            case StrRef s -> {
                int cap = functions.capacity(s.cap(), s.span(), "str[_]", "string capacity");
                yield cap == BAD_SIZE ? Type.ERROR : new Type.Str(cap);
            }
            case ListRef l -> sized(resolveType(l.elem()), l.cap(), l.span(), "list[", "list capacity", Type.ListT::new);
            case ArrayRef a -> sized(resolveType(a.elem()), a.len(), a.span(), "[", "array length", Type.ArrayT::new);
            case MapRef m -> {
                Type k = resolveType(m.key());
                if (!orderable(k, m.key().span(), "the keys of a map",
                    "key it by something else, such as a name, and keep the function in the value",
                    "key it by something that is not secret, and keep the secret in the value")) {
                    yield Type.ERROR;
                }
                Type v = resolveType(m.value());
                int cap = functions.capacity(m.cap(), m.span(), "map[" + k + ", " + v + "; _]", "map capacity");
                yield cap == BAD_SIZE || Type.isError(k) || Type.isError(v) ? Type.ERROR : new Type.MapT(k, v, cap);
            }
            case SetRef st -> {
                Type e = resolveType(st.elem());
                if (!orderable(e, st.elem().span(), "the values of a set", "keep them in a list instead", "keep them in a list instead")) {
                    yield Type.ERROR;
                }
                if (st.whole()) {
                    if (Type.isError(e)) yield Type.ERROR;
                    Integer n = Functions.flagCount(e);
                    if (n == null) {
                        diags.error(Code.E0210, st.span(), "set[" + e + "] needs a capacity: only a set of an enum whose variants "
                            + "carry no values may leave it out", "write the most values it holds: set[" + e + "; 16]");
                        yield Type.ERROR;
                    }
                    yield new Type.SetT(e, n);
                }
                yield sized(e, st.cap(), st.span(), "set[", "set capacity", Type.SetT::new);
            }
            case DequeRef dq -> sized(resolveType(dq.elem()), dq.cap(), dq.span(), "deque[", "deque capacity", Type.DequeT::new);
            case TupleRef t -> {
                List<Type> elems = resolveTypes(t.elems());
                yield elems.stream().anyMatch(Type::isError) ? Type.ERROR : new Type.TupleT(elems);
            }
            case FnRef fr -> {
                List<Type> ps = resolveTypes(fr.params());
                Type ret = fr.ret() == null ? Type.VOID : resolveType(fr.ret());
                yield ps.stream().anyMatch(Type::isError) || Type.isError(ret) ? Type.ERROR : new Type.FnT(ps, ret);
            }
            case NamedRef n when n.qualifier() != null -> {
                Integer s = qualifierScope(n.qualifier(), n.span());
                if (s == null) yield Type.ERROR;
                if (structs.in(s, n.name()) != null) yield named(structs.in(s, n.name()), n);
                if (enums.in(s, n.name()) != null) yield named(enums.in(s, n.name()), n);
                if (aliases.in(s, n.name()) != null) yield aliased(aliases.in(s, n.name()), n);
                diags.error(Code.E0103, n.span(), "`" + n.qualifier() + "` has no type `" + n.name() + "`");
                yield Type.ERROR;
            }
            case NamedRef n -> {
                if (ctx.typeParams.containsKey(n.name())) {
                    if (!n.args().isEmpty()) {
                        diags.error(Code.E0103, n.span(), "type parameter `" + n.name() + "` takes no type arguments",
                            "write " + n.name());
                        yield Type.ERROR;
                    }
                    yield ctx.typeParams.get(n.name());
                }
                if (structs.containsKey(n.name())) yield named(structs.get(n.name()), n);
                if (enums.containsKey(n.name())) yield named(enums.get(n.name()), n);
                if (aliases.containsKey(n.name())) yield aliased(aliases.get(n.name()), n);
                String to = switch (n.name()) {
                    case "int", "long", "isize", "usize", "Int", "integer" -> "i64";
                    case "float", "double", "Float" -> "f64";
                    case "boolean", "Bool" -> "bool";
                    case "char", "byte" -> "u8";
                    default -> null;
                };
                diags.fixable(Code.E0103, n.span(), "unknown type `" + n.name() + "`", typeHint(n.name()),
                    to == null ? List.of() : List.of(new Edit(n.span(), to)));
                yield Type.ERROR;
            }
        };
    }

    /** The distinct type `type a = distinct t;` declares, of a primitive type t; an error for any other. */
    private Type distinct(TypeAlias a, Type t) {
        if (Type.isError(t) || !a.generics.params.isEmpty()) return Type.ERROR;
        if (!(t instanceof Type.Prim p) || p.distinct() != null) {
            return error(Code.E0220, a.typeRef.span(), "a distinct type is made from a primitive type, not " + t,
                t instanceof Type.Prim ? "a distinct type of a distinct type is a distinct type of its base: type " + a.name + " = distinct "
                    + ((Type.Prim) t).kind().name + ";"
                    : "use a primitive type, such as distinct i64, distinct u32 or distinct f64; for more, declare a struct: struct "
                        + a.name + " { value: " + t + ", }");
        }
        return new Type.Prim(p.kind(), a);
    }

    /**
     * The type that a use of the alias {@code a} names, `Grid` or `Pair<i64>`: its type, resolved where the alias is
     * declared, with the type arguments given standing for its type parameters.
     */
    private Type aliased(TypeAlias a, NamedRef n) {
        visible(a, n.span());
        List<String> params = a.generics.params;
        if (n.args().size() != params.size()) {
            for (TypeRef r : n.args()) resolveType(r);
            return error(Code.E0103, n.span(), params.isEmpty() ? "type `" + a.name + "` has no type parameters"
                    : "type `" + a.name + "` takes " + params.size() + " type argument(s) but " + n.args().size() + " were given",
                params.isEmpty() ? "write " + a.name : "write a type for each parameter: " + a.name + "<" + String.join(", ", params) + ">");
        }
        Map<String, Type> args = new HashMap<>();
        for (int i = 0; i < params.size(); i++) {
            Type t = resolveType(n.args().get(i));
            if (Type.isError(t)) return Type.ERROR;
            args.put(params.get(i), t);
        }
        if (!resolvingAliases.add(a)) {
            return error(Code.E0403, a.span, "type `" + a.name + "` is defined in terms of itself",
                "an alias names a type that exists without it; store linked items in a list and refer to them by index");
        }
        int scope = ctx.scope;
        alang.diag.Source file = ctx.file;
        Map<String, Type> typeParams = ctx.typeParams;
        try {
            enterScope(a);
            ctx.typeParams = args;
            Type t = resolveType(a.typeRef);
            return a.distinct ? distinct(a, t) : t;
        } finally {
            resolvingAliases.remove(a);
            ctx.scope = scope;
            ctx.file = file;
            ctx.typeParams = typeParams;
        }
    }

    /**
     * Whether a value of type t holds a function anywhere in it, which has no order. A struct or enum that contains
     * itself (E0403) is looked into once.
     */
    static boolean hasFunction(Type t) {
        return hasFunction(t, new HashSet<>());
    }

    private static boolean hasFunction(Type t, Set<Item> seen) {
        return switch (t) {
            case Type.FnT f -> true;
            case Type.StructT st -> seen.add(st.decl()) && st.decl().fields.stream().anyMatch(f -> hasFunction(f.type, seen));
            case Type.EnumT et -> seen.add(et.decl())
                && et.decl().variants.stream().anyMatch(v -> v.payload.stream().anyMatch(p -> hasFunction(p, seen)));
            default -> Type.elems(t).stream().anyMatch(e -> hasFunction(e, seen));
        };
    }

    /** What {@link #typeSize} and {@link #anyCapacity} return after reporting an error. */
    static final int BAD_SIZE = Integer.MIN_VALUE;

    /** A constant capacity or length of a type, or BAD_SIZE after reporting an error. */
    int typeSize(Expr e, String what) {
        int n = constSize(e, what);
        return n < 0 ? BAD_SIZE : n;
    }

    /**
     * The `_` of a type: in a parameter's type, the next unknown capacity of the function (see
     * {@link Type#anyCapacity}); anywhere else, an error.
     */
    int anyCapacity(Span span, String written) {
        if (paramCapacities != null) return Type.anyCapacity(paramCapacities[0]++);
        boolean str = written.startsWith("str");
        diags.error(Code.E0217, span, "`_` stands for any capacity only in the type of a function parameter",
            "write a constant here, e.g. " + written.replace("_", str ? "64" : "16") + "; "
                + (str ? "a parameter s: str[_] fits it with str[64](s), which traps (R0004) if it is longer"
                    : "a parameter xs: list[T; _] fits a list[T; 16] with list[T; 16](xs), which traps (R0004) if it is longer"));
        return BAD_SIZE;
    }

    /** While a parameter's type is resolved: how many `_`s the function's parameters have so far. */
    int[] paramCapacities;

    /** The type parameters of {@code f}: type variables as written, and the types an instance was made for. */
    Map<String, Type> typeParamsOf(FnDecl f) {
        Map<String, Type> m = new HashMap<>();
        if (f.iface != null) m.put("Self", new Type.TypeVar("Self", 0, f.iface));
        FnDecl owner = f.origin != null ? f.origin : f;
        for (int i = 0; i < f.typeParams.size(); i++) {
            m.put(f.typeParams.get(i), f.origin != null ? f.typeArgs.get(i) : new Type.TypeVar(f.typeParams.get(i), i, owner));
        }
        return m;
    }

    private String typeHint(String name) {
        return switch (name) {
            case "int", "long", "isize", "usize", "Int", "integer" -> "use a sized integer type such as i32 or i64 (len() returns i64)";
            case "uint" -> "use u32 or u64";
            case "float", "double", "number", "Float" -> "use f64 (or f32)";
            case "string", "String", "text", "char_array" -> "strings have a fixed capacity: str[64]";
            case "char", "byte" -> "use u8 for single bytes; character literals like 'a' are u8-compatible";
            case "boolean", "Bool" -> "use bool";
            case "void", "unit", "None" -> "omit the return type for functions that return nothing";
            case "Vec", "List", "Array", "vector" -> "use list[T; N] (up to N items) or [T; N] (exactly N items)";
            case "HashMap", "Map", "dict", "Dict", "BTreeMap", "TreeMap", "HashSet", "Set", "BTreeSet", "TreeSet" -> Hints.COLLECTIONS;
            case "Optional", "Maybe", "Nullable" -> "an optional value is an Option<T>: Option.Some(x) or Option.None";
            case "Either", "Expected" -> "a value or an error is a Result<T, E>: Result.Ok(x) or Result.Err(e)";
            default -> {
                List<String> names = new ArrayList<>(structs.keySet());
                names.addAll(enums.keySet());
                for (PrimKind k : PrimKind.values()) names.add(k.name);
                yield didYouMean(name, names);
            }
        };
    }

    /** Evaluates a constant size expression; returns -1 after reporting an error. */
    private int constSize(Expr e, String what) {
        // The constants it uses are resolved now, and a `_` in their types is not a parameter's.
        int[] savedCapacities = paramCapacities;
        paramCapacities = null;
        try {
            return constSizeOf(e, what);
        } finally {
            paramCapacities = savedCapacities;
        }
    }

    private int constSizeOf(Expr e, String what) {
        int before = diags.errorCount();
        Type t = expr(e, Type.I64);
        if (diags.errorCount() != before || Type.isError(t)) return -1;
        if (!Type.isInt(t)) {
            diags.error(Code.E0210, e.span, what + " must be an integer constant, found " + t);
            return -1;
        }
        if (!isConst(e)) {
            diags.error(Code.E0209, e.span, what + " must be a compile-time constant",
                isConst(e, true)
                    ? "a constant computed by functions gets its value only once the types are checked, so it cannot "
                        + "size one: compute the size from literals, constants and operators, e.g. const N: i64 = 16;"
                    : "use an integer literal or a `const`, e.g. const N: i64 = 16;");
            return -1;
        }
        // Evaluated now, in this process, like a constant: what the expression builds on the way must fit the
        // same budget, or str[len([[0; 1048576]; 1048576])] would exhaust the memory of the checker itself.
        long need = Layout.add(staticBytes, Temporaries.expr(e));
        if (maxStack > 0 && need > maxStack) {
            diags.error(Code.E0405, e.span, what + " needs up to " + need + " bytes to compute, counting the constants; "
                    + "the budget is " + maxStack + " bytes",
                "compute it from smaller values, or use an integer literal or a `const`; --max-stack sets the budget");
            return -1;
        }
        Object v = evalConst(e);
        if (v == null) return -1;
        long n = (Long) v;
        // A u64 above 2^63 is negative as a long, so `n < 1` also rejects it.
        if (n < 1 || n > MAX_SIZE) {
            String found = Type.kind(t) == PrimKind.U64 ? Long.toUnsignedString(n) : Long.toString(n);
            diags.error(Code.E0210, e.span, what + " must be between 1 and " + MAX_SIZE + ", found " + found);
            return -1;
        }
        return (int) n;
    }

    private boolean checkRecursiveTypes() {
        boolean found = false;
        List<Item> types = new ArrayList<>(structs.values());
        types.addAll(enums.values());
        for (Item d : types) {
            Type t = d instanceof StructDecl s ? new Type.StructT(s) : new Type.EnumT((EnumDecl) d);
            if (contains(t, d, new HashSet<>())) {
                diags.error(Code.E0403, d.span, (t instanceof Type.StructT ? "struct" : "enum") + " `" + d.name
                    + "` contains itself and would have infinite size",
                    "store related items in a fixed-capacity list and refer to them by index");
                found = true;
            }
        }
        return found;
    }

    /** Does a value of type {@code t} (transitively) contain the declaration {@code target}? */
    private boolean contains(Type t, Object target, Set<Object> visiting) {
        List<Type> children = new ArrayList<>();
        Object key = null;
        switch (t) {
            case Type.StructT s -> {
                key = s.decl();
                for (Field f : s.decl().fields) children.add(f.type);
            }
            case Type.EnumT e -> {
                key = e.decl();
                for (Variant v : e.decl().variants) children.addAll(v.payload);
            }
            default -> children.addAll(Type.elems(t));
        }
        if (key != null && !visiting.add(key)) return false;
        for (Type c : children) {
            if (c instanceof Type.StructT s && Ast.origin(s.decl()) == target) return true;
            if (c instanceof Type.EnumT e && Ast.origin(e.decl()) == target) return true;
            if (contains(c, target, visiting)) return true;
        }
        return false;
    }

    // =================================================================== functions

    final Set<FnDecl> signed = new HashSet<>();

    // =================================================================== interfaces

    /** The constants that hold the default values of parameters, in the order they were made (see {@link Functions#defaults}). */
    final List<ConstDecl> defaultValues = new ArrayList<>();

    /** What {@link #functionValue} returns for an argument that is a function value, whose function is known only when it runs. */
    static final FnDecl DYNAMIC = new FnDecl(null, null, "$dynamic", false, List.of(), List.of(), List.of(), null,
        List.of(), List.of(), List.of(), List.of(), null);

    /** What {@link #namedCapacity} returns for a name that is no capacity parameter. */
    static final int NOT_CAPACITY = Integer.MAX_VALUE;

    /** The callees each routine has only through a call of a function value (see {@link Functions#dynamicCallees}). */
    final Map<Routine, Set<FnDecl>> dynamicEdges = new HashMap<>();

    // =================================================================== scopes

    void checkNameFree(String name, Span span) {
        if (consts.containsKey(name)) {
            diags.error(Code.E0105, span, "`" + name + "` is already a constant", "choose a different name");
        } else if (typeExists(name)) {
            diags.error(Code.E0105, span, "`" + name + "` is already a type", "choose a different name");
        }
    }

    LocalVar declare(String name, Span span, Type type, boolean mutable) {
        return declare(name, span, type, mutable, false);
    }

    /** As {@link #declare(String, Span, Type, boolean)}; {@code byRef} for a name of storage elsewhere (`for x in mut xs`). */
    LocalVar declare(String name, Span span, Type type, boolean mutable, boolean byRef) {
        LocalVar prev = visibleIn(ctx, name);
        if (prev != null) {
            diags.error(Code.E0105, span, "`" + name + "` is already defined at line " + prev.span.line(),
                "ALang has no shadowing; choose a new name such as " + name + "2 or a more descriptive one");
        }
        checkNameFree(name, span);
        LocalVar v = new LocalVar(name, span, type, mutable, byRef, ctx.routine.locals.size());
        ctx.routine.locals.add(v);
        ctx.scopes.peek().put(name, v);
        return v;
    }

    LocalVar lookupLocal(String name) {
        for (Map<String, LocalVar> scope : ctx.scopes) {
            LocalVar v = scope.get(name);
            if (v != null) return v;
        }
        if (ctx.inEnsures && name.equals("result") && ctx.fn != null && ctx.fn.resultVar != null) return ctx.fn.resultVar;
        // In a closure: a variable around it, which it gets a copy of.
        if (ctx.outer != null) return closures.capture(name);
        return null;
    }

    /** The variable a name names in the context {@code c} or around it, making no capture: null for none. */
    static LocalVar visibleIn(Ctx c, String name) {
        for (; c != null; c = c.outer) {
            for (Map<String, LocalVar> scope : c.scopes) {
                LocalVar v = scope.get(name);
                if (v != null) return v;
            }
        }
        return null;
    }

    private List<String> visibleValueNames() {
        List<String> out = new ArrayList<>(consts.keySet());
        for (Map<String, LocalVar> s : ctx.scopes) out.addAll(s.keySet());
        return out;
    }

    // =================================================================== statements

    /** {@code base}, or else base2, base3, ...: the first that names no local in scope, constant, type or function. */
    String freshName(String base) {
        String name = base;
        for (int k = 2; visibleIn(ctx, name) != null || consts.containsKey(name) || typeExists(name) || fns.containsKey(name); k++) {
            name = base + k;
        }
        return name;
    }

    // ------------------------------------------------------------------ match

    /** How the names of a pattern become variables, of the type of the value they take. */
    interface Binder {
        LocalVar bind(BindPat b, Type t);
    }

    /**
     * For a pattern an earlier arm repeats exactly, a literal or a variant whose payload it takes whole: the text the
     * message names it by ("" for a str), else null.
     */
    static String duplicate(List<Pattern> rows, Pattern p, Type t) {
        for (Pattern r : rows) {
            switch (p) {
                case IntPat i when r instanceof IntPat ri && ri.value.equals(i.value) -> {
                    return i.value.toString();
                }
                case StrPat s when r instanceof StrPat rs && java.util.Arrays.equals(rs.value, s.value) -> {
                    return "";
                }
                case BoolPat b when r instanceof BoolPat rb && rb.value == b.value -> {
                    return String.valueOf(b.value);
                }
                case VariantPat v when r instanceof VariantPat rv && rv.variant == v.variant && Statements.takesPayload(v) && Statements.takesPayload(rv)
                    && t instanceof Type.EnumT et -> {
                    return et.decl().name + "." + v.variant.name;
                }
                default -> { }
            }
        }
        return null;
    }

    // =================================================================== expressions

    /**
     * Type-checks {@code e}. {@code expected} is the type the context wants (or null); it is
     * used to type literals. The caller still verifies assignability.
     */
    Type expr(Expr e, Type expected) {
        Type t = exprInner(e, expected);
        e.type = t;
        return t;
    }

    private Type exprInner(Expr e, Type expected) {
        return switch (e) {
            case IntLit i -> intLit(i, expected);
            case FloatLit f -> {
                Type t = expected != null && Type.kind(expected) == PrimKind.F32 ? Type.F32 : Type.F64;
                floatLiteralRange(f, f.valueAs(Type.kind(t)), t);
                yield t;
            }
            case StrLit s -> new Type.Str(s.value.length);
            case BoolLit b -> Type.BOOL;
            case Name n -> name(n, expected);
            case FieldAccess f -> fieldAccess(f, expected);
            case Index ix -> index(ix);
            case Call c -> call(c, expected);
            case VariantCall v -> variantCall(v, expected);
            case StructLit s -> structLit(s, expected);
            case Convert c -> convert(c);
            case Resize r -> resize(r);
            case Unary u -> unary(u, expected);
            case Binary b -> binary(b, expected);
            case Try t -> tryExpr(t);
            case ArrayLit a -> arrayLit(a, expected);
            case Repeat r -> repeat(r, expected);
            case IfExpr i -> ifExpr(i, expected);
            case MatchExpr m -> statements.matchExpr(m, expected);
            case TupleLit t -> tupleLit(t, expected);
            case LoopExpr l -> statements.loopExpr(l, expected);
            case CallValue c -> functions.callValue(c);
            case SliceExpr s -> sliceExpr(s);
            case Lambda l -> closures.value(l);
        };
    }

    /** A character beyond ASCII where a byte (a u8 or i8) is wanted: its code point takes more than one byte in UTF-8. */
    void codePointNotByte(Span at, java.math.BigInteger cp, Type t) {
        diags.error(Code.E0202, at, statements.exprTextOf(at) + " is the code point U+" + String.format(java.util.Locale.ROOT, "%04X", cp)
                + ", not a byte, and cannot be a " + t,
            "a character beyond ASCII takes more than one byte in UTF-8; compare it with the u32 code points of chars(s), "
                + "or add it to a str with push_char(mut s, " + statements.exprTextOf(at) + ")");
    }

    private Type intLit(IntLit i, Type expected) {
        if (i.codePoint && expected != null && Type.isInt(expected) && Type.kind(expected).bits == 8) {
            codePointNotByte(i.span, i.value, expected);
            return expected;
        }
        if (expected != null && Type.isInt(expected)) {
            if (!Type.kind(expected).fits(i.value)) {
                diags.error(Code.E0202, i.span, "literal " + i.value + " does not fit in " + expected,
                    expected + " holds " + Type.kind(expected).min() + ".." + Type.kind(expected).max());
            }
            return expected;
        }
        if (expected != null && Type.isFloat(expected)) {
            floatLiteralRange(i, i.floatValue(Type.kind(expected)), expected);
            return expected;
        }
        if (PrimKind.I64.fits(i.value)) return Type.I64;
        if (PrimKind.U64.fits(i.value)) return Type.U64;
        if (PrimKind.I128.fits(i.value)) return new Type.Prim(PrimKind.I128);
        if (PrimKind.U128.fits(i.value)) return new Type.Prim(PrimKind.U128);
        return error(Code.E0202, i.span, "literal " + i.value + " does not fit in any integer type");
    }

    private Type index(Index ix) {
        Type tt = expr(ix.target, null);
        if (tt instanceof Type.MapT mt) {
            Type kt = expr(ix.index, mt.key());
            if (!Type.isError(kt) && !Type.assignable(kt, mt.key())) {
                diags.error(Code.E0201, ix.index.span, "the keys of " + mt + " are " + mt.key() + ", found " + kt);
            }
            return mt.value();
        }
        if (tt instanceof Type.SetT st) {
            expr(ix.index, st.elem());
            return error(Code.E0212, ix.target.span, "a set has no positions to index",
                "ask whether it holds a value with contains(" + exprText(ix.target) + ", x), or go through it: for x in "
                    + exprText(ix.target) + " { }");
        }
        Type it = expr(ix.index, Type.I64);
        if (!Type.isInt(it) && !Type.isError(it)) diags.error(Code.E0212, ix.index.span, "index must be an integer, found " + it);
        else if (wide(it)) notWide(ix.index.span, "an index", it);
        if (Type.isError(tt)) return Type.ERROR;
        Type elem = Type.elementOf(tt);
        if (elem == null) diags.error(Code.E0212, ix.target.span, "cannot index a value of type " + tt);
        return elem == null ? Type.ERROR : elem;
    }

    /** A literal too large for its float type would silently become inf; integer literals get E0202 too. */
    private void floatLiteralRange(Expr lit, double value, Type t) {
        if (Double.isInfinite(value) && !(lit instanceof FloatLit f && f.named)) {
            diags.error(Code.E0202, lit.span, "literal " + exprText(lit) + " is too large for " + t + " and would become inf",
                Type.kind(t) == PrimKind.F32 ? "f32 holds magnitudes up to about 3.4e38; use f64" : "f64 holds magnitudes up to about 1.8e308");
        }
    }

    private Type name(Name n, Type expected) {
        LocalVar v = lookupLocal(n.name);
        if (v != null && v.type instanceof Type.FnT && boundFunction(v) != null) {
            // A parameter that an instance was given a function by name for, used as a value: that function.
            n.function = boundFunction(v);
            if (!closures.storable(n.function, n.span, "`" + n.name + "`, the closure at line " + n.function.span.line() + ",")) {
                return Type.ERROR;
            }
            functions.escape(n.function);
            return v.type;
        }
        if (v != null) {
            n.local = v;
            For lent = ctx.lent.get(v);
            if (lent != null) {
                diags.error(Code.E0208, n.span, "`" + n.name + "` is being changed through `" + lent.name + "` of `for "
                        + lent.name + " in mut " + exprText(lent.from) + "`, and cannot be used in that loop otherwise",
                    "use " + lent.name + " for the element; to work with the rest too, go through the indexes: for i in 0..len("
                        + exprText(lent.from) + ") { }");
            }
            return v.type;
        }
        FnDecl fd = fns.get(n.name);
        if (fd != null) {
            // A function used as a value.
            visible(fd, n.span);
            FnDecl got = functions.fnValue(n, fd, expected);
            n.function = got;
            return got == null ? Type.ERROR : Functions.fnType(got);
        }
        int cap = functions.namedCapacity(n.name);
        // One in no parameter's type was reported where it is declared.
        if (cap == BAD_SIZE) return Type.ERROR;
        if (cap != NOT_CAPACITY) {
            // A capacity parameter is an i64, a constant of each instance.
            if (cap >= 0) n.capacity = (long) cap;
            return Type.I64;
        }
        ConstDecl c = consts.get(n.name);
        if (c != null) {
            visible(c, n.span);
            ensureConst(c);
            n.constant = c;
            return c.type;
        }
        if (enums.containsKey(n.name)) {
            return error(Code.E0201, n.span, "`" + n.name + "` is an enum type, not a value",
                "use one of its variants: " + n.name + "." + enums.get(n.name).variants.get(0).name);
        }
        if (structs.containsKey(n.name)) {
            return error(Code.E0201, n.span, "`" + n.name + "` is a struct type, not a value",
                "build a value with named fields: " + n.name + "(field: value, ...)");
        }
        unknownName(n);
        return Type.ERROR;
    }

    /**
     * The enum that has a variant named {@code name}, if exactly one that the program can name does: Option for
     * `Some` and `None`, Result for `Ok` and `Err`.
     */
    private EnumDecl variantOwner(String name) {
        EnumDecl found = null;
        for (EnumDecl d : enums.values()) {
            if (enums.get(d.name) != d || d.variants.stream().noneMatch(v -> v.name.equals(name))) continue;
            if (found != null) return null;
            found = d;
        }
        return found;
    }

    void unknownName(Name n) {
        if (n.name.equals("result")) {
            diags.error(Code.E0501, n.span, "`result` can only be used in `ensures` of a function that returns a value");
            return;
        }
        if (ctx.defaultOf != null && ctx.defaultOf.params.stream().anyMatch(p -> p.name().equals(n.name))) {
            diags.error(Code.E0101, n.span, "a default value cannot use the parameter `" + n.name + "`",
                "a default is a constant, the same for every call; to start from `" + n.name + "`, leave out the default "
                    + "and have callers pass it");
            return;
        }
        String hint = switch (n.name) {
            case "null", "nil", "None", "NULL", "undefined" ->
                "ALang has no null; a value that may be absent is an Option<T>: Option.None, or Option.Some(x)";
            case "self", "this" -> "there are no methods or `self`; pass the value as a parameter";
            case "Math", "math", "Integer", "Long", "Double", "Float", "Number", "sys", "std", "numpy", "np" ->
                "the constants of a number type are written after it: i64.MAX, i64.MIN, u8.MAX, f64.PI, f64.E, f64.INFINITY, "
                    + "f64.NAN, f64.EPSILON; functions such as sqrt, abs and pow are called by their plain names";
            case "True", "False", "TRUE", "FALSE" -> "booleans are lowercase: true, false";
            default -> fns.containsKey(n.name) || Builtin.byName(n.name) != null
                ? "`" + n.name + "` is a function; call it with parentheses: " + n.name + "(...)"
                : variantOwner(n.name) != null
                ? "an enum variant is written with its enum's name: " + variantOwner(n.name).name + "." + n.name
                : didYouMean(n.name, visibleValueNames());
        };
        List<Edit> fix = switch (n.name) {
            case "True", "False", "TRUE", "FALSE" -> List.of(new Edit(n.span, n.name.toLowerCase(java.util.Locale.ROOT)));
            default -> variantOwner(n.name) != null && !fns.containsKey(n.name) && Builtin.byName(n.name) == null
                ? List.of(new Edit(n.span, variantOwner(n.name).name + "." + n.name)) : List.of();
        };
        diags.fixable(Code.E0101, n.span, "unknown name `" + n.name + "`", hint, fix);
    }

    private Type fieldAccess(FieldAccess f, Type expected) {
        // ns.NAME, a constant of the file imported as ns, and ns.Enum.Variant.
        if (f.target instanceof Name n && lookupLocal(n.name) == null && !consts.containsKey(n.name) && !enums.containsKey(n.name)
            && aliasScope(n.name) != null) {
            int s = aliasScope(n.name);
            ConstDecl c = consts.in(s, f.name);
            if (c == null && fns.in(s, f.name) != null) {
                // ns.f as a value.
                FnDecl d = fns.in(s, f.name);
                visible(d, f.span);
                int saved = ctx.scope;
                ctx.scope = d.scope;
                FnDecl got = functions.fnValue(f, d, expected);
                ctx.scope = saved;
                f.function = got;
                return got == null ? Type.ERROR : Functions.fnType(got);
            }
            if (c == null) return error(Code.E0101, f.span, "`" + n.name + "` has no constant `" + f.name + "`");
            visible(c, f.span);
            ensureConst(c);
            f.constant = c;
            return c.type;
        }
        if (f.target instanceof FieldAccess q && q.target instanceof Name n && lookupLocal(n.name) == null
            && !consts.containsKey(n.name) && !enums.containsKey(n.name) && aliasScope(n.name) != null) {
            EnumDecl d = enums.in(aliasScope(n.name), q.name);
            if (d == null) return error(Code.E0103, q.span, "`" + n.name + "` has no enum `" + q.name + "`");
            visible(d, q.span);
            return variantRef(f, d, n.name + ".", expected);
        }
        if (f.target instanceof Name n && lookupLocal(n.name) == null && !consts.containsKey(n.name)) {
            EnumDecl d = enums.get(n.name);
            if (d != null) {
                visible(d, n.span);
                return variantRef(f, d, "", expected);
            }
        }
        Type t = expr(f.target, null);
        if (Type.isError(t)) return Type.ERROR;
        if (t instanceof Type.TupleT tt) {
            int n = tt.elems().size();
            int idx = f.name.matches("[0-9]{1,6}") ? Integer.parseInt(f.name) : -1;
            if (idx < 0 || idx >= n) {
                return error(Code.E0106, f.nameSpan, "a tuple of " + n + " elements has no element `" + f.name + "`",
                    "its elements are numbered from 0 to " + (n - 1) + ": " + exprText(f.target) + ".0");
            }
            f.fieldIndex = idx;
            return tt.elems().get(idx);
        }
        if (Type.isSecret(t)) {
            sealedSecret(f.span, "`" + exprText(f.target) + "` is a " + t + ", whose value cannot be read directly");
            return Type.ERROR;
        }
        if (t instanceof Type.StructT st) {
            int idx = st.decl().fieldIndex(f.name);
            if (idx < 0) {
                return error(Code.E0106, f.nameSpan, "struct `" + st.decl().name + "` has no field `" + f.name + "`",
                    didYouMean(f.name, st.decl().fieldNames()));
            }
            f.fieldIndex = idx;
            return st.decl().fields.get(idx).type;
        }
        String hint = null;
        List<Edit> fix = List.of();
        if (Type.elementOf(t) != null || t instanceof Type.MapT || t instanceof Type.SetT) {
            String builtin = switch (f.name) {
                case "len", "length", "size", "count" -> "len";
                case "cap", "capacity" -> "cap";
                default -> null;
            };
            hint = builtin != null ? "use the builtin " + builtin + "(x)" : "arrays, lists and strings have no fields; use builtins such as len(x)";
            String target = wholeText(f.target);
            if (builtin != null && target != null && f.span.line() == f.nameSpan.line()) {
                fix = List.of(new Edit(new Span(f.span.line(), f.span.col(), f.nameSpan.col() + f.nameSpan.length() - f.span.col(),
                    f.span.file()), builtin + "(" + target + ")"));
            }
        }
        diags.fixable(Code.E0106, f.nameSpan, "a value of type " + t + " has no field `" + f.name + "`", hint, fix);
        return Type.ERROR;
    }

    private static String joinTypes(List<Type> ts) {
        return String.join(", ", ts.stream().map(Type::toString).toList());
    }

    // ------------------------------------------------------------------ calls

    private Type call(Call c, Type expected) {
        Builtin b = Builtin.byName(c.name);
        if (b != null) {
            c.builtin = b;
            int mark = diags.mark();
            int errors = diags.errorCount();
            Type t = builtins.builtin(c, b, expected);
            if (diags.errorCount() == errors) dequeArgs(c, b);
            if (diags.errorCount() == errors) wideArgs(c, b, t);
            secretArgs(c, b, mark);
            functions.unordered(c, b);
            checkMutCallPosition(c, t);
            Name swapped = b == Builtin.SWAP && !c.args.isEmpty() ? rootName(c.args.get(0).expr()) : null;
            checkAliasing(c.args, swapped == null ? null : "to exchange two elements of one list, array or str, use swap(mut "
                + swapped.name + ", i, j)");
            return t;
        }
        FnDecl f = fns.get(c.name);
        if (f == null && ops.get(c.name) != null && lookupLocal(c.name) == null) return functions.opCall(c, ops.get(c.name));
        if (f == null) {
            LocalVar fv = lookupLocal(c.name);
            if (fv != null && fv.type instanceof Type.FnT ft) {
                // A parameter of a function type: in an instance, the function the call gave it.
                FnDecl bound = boundFunction(fv);
                return bound != null ? callFunction(c, bound) : callFnParam(c, fv, ft);
            }
            if (fv == null && aliases.get(c.name) != null && aliases.get(c.name).distinct) {
                return distinctCall(c, aliases.get(c.name), new NamedRef(c.nameSpan, c.name, null, List.of()));
            }
            if (structs.containsKey(c.name) && c.args.isEmpty() && fv == null) {
                // P() of a struct whose fields all have default values.
                StructLit lit = c.asExpr instanceof StructLit sl ? sl : new StructLit(c.span, c.name, new ArrayList<>());
                c.asExpr = lit;
                Type t = expr(lit, null);
                return t;
            }
            for (Arg a : c.args) expr(a.expr(), null);
            if (structs.containsKey(c.name)) {
                diags.error(Code.E0213, c.span, "struct values need named fields",
                    "write " + c.name + "(" + String.join(": ..., ", structs.get(c.name).fieldNames()) + ": ...)");
            } else if (enums.containsKey(c.name)) {
                diags.error(Code.E0201, c.nameSpan, "`" + c.name + "` is an enum type; build a variant instead",
                    "write " + c.name + "." + enums.get(c.name).variants.get(0).name);
            } else if (fv != null) {
                diags.error(Code.E0102, c.nameSpan, "`" + c.name + "` is a " + fv.type + ", not a function",
                    "a parameter can hold a function: fn apply(f: fn(i64) -> i64, x: i64) -> i64 { return f(x); }");
            } else if (variantOwner(c.name) != null) {
                // `Some(3)`, `Circle(2.0)`: a variant, which is written with its enum's name.
                String qualified = variantOwner(c.name).name + "." + c.name;
                diags.fixable(Code.E0102, c.nameSpan, "unknown function `" + c.name + "`",
                    "an enum variant is written with its enum's name: " + qualified + "(...)", List.of(new Edit(c.nameSpan, qualified)));
            } else {
                String to = renamedBuiltin(c.name);
                diags.fixable(Code.E0102, c.nameSpan, "unknown function `" + c.name + "`", functionHint(c.name),
                    to == null ? List.of() : List.of(new Edit(c.nameSpan, to)));
            }
            return Type.ERROR;
        }
        visible(f, c.nameSpan);
        return callFunction(c, f);
    }

    /**
     * `UserId(x)` of a distinct type: the conversion of x to its base, as `i64(x)` would make it, whose type is the
     * distinct type.
     */
    private Type distinctCall(Call c, TypeAlias a, NamedRef ref) {
        Type t = aliased(a, ref);
        if (c.args.size() != 1 || c.args.get(0).mut()) {
            for (Arg arg : c.args) expr(arg.expr(), null);
            return Type.isError(t) ? t : error(Code.E0204, c.span, "`" + a.name + "(x)` converts one value to " + a.name,
                "write " + a.name + "(x), with x a number or the text of one");
        }
        if (!(t instanceof Type.Prim p)) return Type.ERROR;
        Convert conv = new Convert(c.span, p.kind(), c.args.get(0).expr());
        c.asExpr = conv;
        Type base = expr(conv, null);
        return Type.isError(base) ? base : t;
    }

    /**
     * E0203 for a deque given to a builtin that does not take one: a deque is changed at its ends and read by position, so
     * only these work on it as a whole.
     */
    private void dequeArgs(Call c, Builtin b) {
        switch (b) {
            case LEN, CAP, PUSH, PUSH_FRONT, POP, POP_FRONT, CLEAR, FIRST, LAST, CONTAINS, PRINT, APPEND, TO_JSON, COMPARE,
                 ASSERT_EQ -> {
                return;
            }
            default -> { }
        }
        for (Arg a : c.args) {
            if (a.expr().type instanceof Type.DequeT dq) {
                diags.error(Code.E0203, a.span(), b.name + "() does not take a deque, found " + dq,
                    "a deque has push, push_front, pop, pop_front, clear, len, cap, first, last, contains and q[i]; for the "
                        + "rest, copy it to a list: var xs: list[" + dq.elem() + "; " + dq.cap() + "] = []; for x in "
                        + exprText(a.expr()) + " { push(mut xs, x); }");
                return;
            }
        }
    }

    /** Whether {@code t} is i128 or u128. */
    static boolean wide(Type t) {
        return t instanceof Type.Prim p && p.kind().wide();
    }

    /** Whether a value of type {@code t} holds an i128 or u128 anywhere. */
    static boolean holdsWide(Type t) {
        return switch (t) {
            case Type.Prim p -> p.kind().wide();
            case Type.StructT st -> st.decl().fields.stream().anyMatch(f -> f.type != null && holdsWide(f.type));
            case Type.EnumT et -> et.decl().variants.stream().anyMatch(v -> v.payload.stream().anyMatch(Checker::holdsWide));
            default -> Type.elems(t).stream().anyMatch(Checker::holdsWide);
        };
    }

    void notWide(Span at, String what, Type t) {
        diags.error(Code.E0203, at, what + " takes an i64 or a narrower integer, found " + t,
            "convert it: i64(x) (it traps if the value does not fit)");
    }

    /**
     * The builtins that take i128 and u128 values: those that print, compare, order or move them, and min, max and abs.
     * The rest of the math is for 64 bits and narrower (E0203).
     */
    private static final Set<Builtin> WIDE_BUILTINS = EnumSet.of(Builtin.PRINT, Builtin.APPEND, Builtin.ASSERT_EQ,
        Builtin.COMPARE, Builtin.SORT, Builtin.SORT_BY, Builtin.SORT_BY_KEY, Builtin.REVERSE, Builtin.LEN, Builtin.CAP,
        Builtin.PUSH, Builtin.POP, Builtin.POP_FRONT, Builtin.PUSH_FRONT, Builtin.INSERT, Builtin.REMOVE, Builtin.CLEAR,
        Builtin.EXTEND, Builtin.CONTAINS, Builtin.INDEX_OF, Builtin.FIRST, Builtin.LAST, Builtin.SWAP, Builtin.MIN,
        Builtin.MAX, Builtin.ABS, Builtin.TO_JSON, Builtin.FROM_JSON, Builtin.GET, Builtin.GET_OR, Builtin.KEYS, Builtin.VALUES,
        Builtin.IS_SORTED, Builtin.BINARY_SEARCH, Builtin.UNIQUE, Builtin.DEDUP, Builtin.ANY, Builtin.ALL, Builtin.COUNT_IF,
        Builtin.FIND_INDEX, Builtin.TRANSFORM, Builtin.FOLD, Builtin.RETAIN, Builtin.UNWRAP_OR, Builtin.OK_OR, Builtin.OK, Builtin.IS_SOME,
        Builtin.IS_NONE, Builtin.IS_OK, Builtin.IS_ERR);

    /** E0203 for an i128 or u128 given to a builtin that does not take one. */
    private void wideArgs(Call c, Builtin b, Type result) {
        if (b == Builtin.FROM_JSON && holdsWide(result)) {
            diags.error(Code.E0203, c.span, "from_json() does not read an i128 or u128, found " + result,
                "read the number as a str field and convert it: i128(s)");
            return;
        }
        if (WIDE_BUILTINS.contains(b)) return;
        for (Arg a : c.args) {
            if (a.expr().type != null && holdsWide(a.expr().type)) {
                diags.error(Code.E0203, a.span(), b.name + "() does not take an i128 or u128, found " + a.expr().type,
                    "i128 and u128 have + - * / %, the bit operators, comparisons, conversions, print, min, max, abs and "
                        + "sorting; for the rest, convert to i64 where the value fits: i64(x)");
                return;
            }
        }
    }

    /** The function that the parameter {@code fv} of a function type stands for in the instance being checked, or null. */
    private FnDecl boundFunction(LocalVar fv) {
        return boundIn(ctx, fv);
    }

    /** As {@link #boundFunction}, in the context {@code c}: a closure's capture of such a parameter stands for it too. */
    static FnDecl boundIn(Ctx c, LocalVar fv) {
        while (c != null && c.fn != null && c.fn.boundCaptures.containsKey(fv)) {
            fv = c.fn.boundCaptures.get(fv);
            c = c.outer;
        }
        if (c == null || c.fn == null || c.fn.origin == null) return null;
        int i = c.fn.paramVars.indexOf(fv);
        return i >= 0 && i < c.fn.fnArgs.size() ? c.fn.fnArgs.get(i) : null;
    }

    /** A call of a parameter of a function type, in a function checked as written: its arguments against the type. */
    private Type callFnParam(Call c, LocalVar fv, Type.FnT ft) {
        c.fnParam = fv;
        if (ctx.routine != null) ctx.routine.dynamicCalls.add(ft);
        checkMutCallPosition(c, ft.ret());
        if (functions.fnTypeArgs(c.args, c.span, c.name, ft)) checkAliasing(c.args);
        return ft.ret();
    }

    /** Whether {@code e} is a literal whose type its context decides: a number, or an array or tuple literal. */
    private static boolean literalArgument(Expr e) {
        return isUntyped(e) || isArrayLiteral(e);
    }

    Type callFunction(Call c, FnDecl f) {
        c.fn = f;
        functions.signature(f);
        checkMutCallPosition(c, f.ret);
        // Checked again (an argument's type is worked out twice in some places): the defaults added last time go.
        if (c.given >= 0) c.args.subList(c.given, c.args.size()).clear();
        c.given = c.args.size();
        if (!argumentCountFits(c, f)) return f.ret;
        int before = diags.errorCount();
        // What each `_` of the parameters' types stands for in this call, each type parameter, and each function.
        Map<Integer, Integer> caps = new HashMap<>();
        Map<Integer, Type> types = new HashMap<>();
        FnDecl[] fnArgs = new FnDecl[f.params.size()];
        checkArguments(c, f, caps, types, fnArgs);
        checkAliasing(c.args);
        addDefaultArguments(c, f);
        checkTypeArguments(c, f, types, before);
        if (ctx.routine != null) for (FnDecl v : fnArgs) if (v != null && v != DYNAMIC) ctx.routine.fnValues.add(v);
        if (f.generic() && diags.errorCount() == before && ctx.routine != null && !asWritten()
                && f.paramVars.stream().noneMatch(pv -> Type.isError(pv.type))) {
            FnDecl inst = instanceFor(f, caps, types, fnArgs);
            if (inst != null) c.fn = inst;
        }
        if (ctx.routine != null) ctx.routine.callees.add(c.fn);
        else if (computing != null && c.fn != null) computing.callees.add(c.fn);
        // A parameter whose type failed to resolve (reported where it is declared) binds none of the capacities
        // and types it names, so the result cannot be worked out: an error, which the caller reports nothing more of.
        if (f.generic() && f.paramVars.stream().anyMatch(pv -> Type.isError(pv.type))) return Type.ERROR;
        // A result with capacity parameters, -> list[T; N], has what the arguments gave them.
        Type result = Type.substituteCaps(Type.substituteTypes(f.ret, f, types), caps);
        // A type parameter the arguments did not fix was reported; its type variable must not reach the caller.
        if (diags.errorCount() != before && !ownTypeVarsOnly(result)) return Type.ERROR;
        return result;
    }

    /** Whether call {@code c} gives {@code f} as many arguments as it takes; if not, reports it and checks them alone. */
    private boolean argumentCountFits(Call c, FnDecl f) {
        int required = f.params.size();
        while (required > 0 && f.defaults.get(required - 1) != null) required--;
        if (c.args.size() >= required && c.args.size() <= f.params.size()) return true;
        if (ctx.routine != null) ctx.routine.callees.add(f);
        String takes = required == f.params.size() ? String.valueOf(required) : required + " to " + f.params.size();
        diags.error(Code.E0204, c.span, "`" + f.name + "` takes " + takes + " argument(s) but "
            + c.args.size() + " were given", "signature: " + signatureText(f));
        for (Arg a : c.args) expr(a.expr(), null);
        return false;
    }

    /**
     * Checks each argument of {@code c} against its parameter of {@code f}, filling in what the call makes of the
     * parameters' capacities ({@code caps}), type parameters ({@code types}) and function values ({@code fnArgs}).
     */
    private void checkArguments(Call c, FnDecl f, Map<Integer, Integer> caps, Map<Integer, Type> types, FnDecl[] fnArgs) {
        int n = c.args.size();
        // The arguments with types of their own come first, so that a literal can take the type that a type
        // parameter gets from another argument: max_of(x, 1) with x: u8 makes the 1 a u8. Then the literals, which
        // give a type of their own when nothing else does, and last the values that give none, `[]` and `Option.None`,
        // whatever their place: first_or([], 5) is first_or(5, []) is an i64.
        boolean[] done = new boolean[n];
        for (int pass = 0; pass < 3; pass++) {
            for (int i = 0; i < n; i++) {
                Arg a = c.args.get(i);
                LocalVar p = f.paramVars.get(i);
                boolean typeVar = Type.hasTypeVar(p.type);
                if (done[i] || pass == 0 && typeVar && contextTyped(a.expr()) || pass == 1 && typeVar && givesNoType(a.expr())) continue;
                done[i] = true;
                if (p.type instanceof Type.FnT ft) fnArgs[i] = functionValue(a, ft, f, caps, types);
                else if (p.byRef) mutArgument(a, p, f, caps, types);
                else valueArgument(a, p, f, caps, types);
            }
        }
    }

    /** Argument {@code a} for {@code mut} parameter {@code p} of {@code f}: a variable of exactly the parameter's type. */
    private void mutArgument(Arg a, LocalVar p, FnDecl f, Map<Integer, Integer> caps, Map<Integer, Type> types) {
        Type want = Type.substituteTypes(p.type, f, types);
        if (!a.mut()) {
            expr(a.expr(), argExpected(want, a.expr()));
            missingMut(a, "parameter `" + p.name + "` of `" + f.name + "` is `mut`",
                "pass a variable by reference: mut " + exprText(a.expr()));
            return;
        }
        Type at = mutPlace(a.expr());
        if (!Type.bind(want, at, true, caps, f, types)) {
            diags.error(Code.E0207, a.span(), "`mut` argument must have exactly type " + want + ", found " + at,
                Type.hasTypeVar(p.type)
                    ? "`mut` parameters cannot convert or widen; only the `_` capacities and type parameters of "
                        + p.type + " take any value"
                    : Type.hasAnyCapacity(want)
                    ? "`mut` parameters cannot convert or widen; only the `_` capacities of " + want + " take any value"
                    : "`mut` parameters cannot convert or widen; declare the variable as " + want);
        }
    }

    /** Argument {@code a} for parameter {@code p} of {@code f}, passed by value: any value assignable to its type. */
    private void valueArgument(Arg a, LocalVar p, FnDecl f, Map<Integer, Integer> caps, Map<Integer, Type> types) {
        if (a.mut()) {
            extraMut(a, "parameter `" + p.name + "` of `" + f.name + "` is not `mut`",
                "remove `mut`; the value is passed read-only");
        }
        Type want = Type.substituteTypes(p.type, f, types);
        if (Type.hasTypeVar(want)) {
            inferFromLiteral(a.expr(), want, f, caps, types);
            want = Type.substituteTypes(want, f, types);
        }
        Type at = expr(a.expr(), argExpected(want, a.expr()));
        if (!Type.bind(want, at, false, caps, f, types)) {
            if (!functions.capacityConflict(f, a, want, at, caps)) mismatch(a.expr(), at, want);
        }
    }

    /** The parameters call {@code c} leaves out get their default values: constants, which need no checking here. */
    private static void addDefaultArguments(Call c, FnDecl f) {
        for (int i = c.args.size(); i < f.params.size(); i++) {
            ConstDecl d = f.defaults.get(i);
            Name value = new Name(c.span, d.name);
            value.constant = d;
            value.type = d.type;
            c.args.add(new Arg(c.span, false, value));
        }
    }

    /**
     * Reports each type parameter of {@code f} that call {@code c} leaves unknown, and, when the call has no errors
     * since {@code before}, each that it fixes to a type without the interfaces the parameter is bound by.
     */
    private void checkTypeArguments(Call c, FnDecl f, Map<Integer, Type> types, int before) {
        for (int i = 0; i < f.typeParams.size(); i++) {
            // One in no parameter's type was reported where it is declared.
            Type v = new Type.TypeVar(f.typeParams.get(i), i, f);
            boolean inParams = f.paramVars.stream().anyMatch(pv -> Functions.mentionsType(pv.type, v));
            if (!types.containsKey(i) && inParams && diags.errorCount() == before) {
                diags.error(Code.E0216, c.span, "cannot tell from the arguments what type `" + f.typeParams.get(i) + "` of `"
                    + f.name + "` stands for", "signature: " + signatureText(f));
            }
        }
        if (diags.errorCount() != before) return;
        for (int i = 0; i < f.typeParams.size() && i < f.boundIfaces.size(); i++) {
            Type t = types.get(i);
            if (t == null || Type.isError(t)) continue;
            for (InterfaceDecl need : f.boundIfaces.get(i)) {
                if (!functions.hasImpl(t, need)) functions.missingImpl(c.span, t, need, "`" + f.name + "` takes a " + f.typeParams.get(i) + " that is " + need.name);
            }
        }
    }

    /**
     * The copy of generic {@code f} made for the capacities, types and functions a call gives it, which is what
     * runs; or null while one of them is not known yet. In a function that is generic itself they are not known;
     * its instances make theirs when they are checked. An argument whose type failed to resolve binds nothing,
     * and the program does not run.
     */
    private FnDecl instanceFor(FnDecl f, Map<Integer, Integer> caps, Map<Integer, Type> types, FnDecl[] fnArgs) {
        List<Integer> known = new ArrayList<>();
        int nc = anyCapacities(f);
        for (int i = 0; i < nc && caps.get(i) != null && caps.get(i) >= 0; i++) known.add(caps.get(i));
        if (known.size() != nc) return null;
        List<Type> typeArgs = new ArrayList<>();
        for (int i = 0; i < f.typeParams.size(); i++) typeArgs.add(types.get(i));
        if (typeArgs.contains(null)) return null;
        for (int i = 0; i < f.params.size(); i++) if (f.paramVars.get(i).type instanceof Type.FnT && fnArgs[i] == null) return null;
        // A function value given to a parameter of a function type stays a value in the instance: null there.
        List<FnDecl> fnValues = new ArrayList<>();
        for (FnDecl v : fnArgs) fnValues.add(v == DYNAMIC ? null : v);
        return instance(f, known, typeArgs, fnValues);
    }

    /**
     * A literal argument for a parameter whose type has type parameters that no other argument fixed: what the
     * literal would be on its own decides them, as in first([1, 2, 3]), where T is i64.
     */
    private void inferFromLiteral(Expr arg, Type want, Object f, Map<Integer, Integer> caps, Map<Integer, Type> types) {
        if (!literalArgument(arg) || arg instanceof ArrayLit al && al.elems.isEmpty()) return;
        Diagnostics saved = diags;
        diags = new Diagnostics(saved.source());
        Type natural = expr(arg, null);
        diags = saved;
        if (Type.isError(natural)) return;
        Type wantElem = want instanceof Type.ListT || want instanceof Type.ArrayT ? Type.elementOf(want)
            : want instanceof Type.SetT st ? st.elem() : null;
        if (wantElem != null && natural instanceof Type.ArrayT at) Type.bind(wantElem, at.elem(), true, caps, f, types);
        else Type.bind(want, natural, false, caps, f, types);
    }

    /**
     * An argument for a parameter of a function type: a function, by its name, or a parameter of a function type
     * passed on. Its parameter and result types must be the parameter's exactly, apart from the type parameters of
     * {@code owner}, which they fix. Returns the function, or null when it is not known yet (a parameter passed on, in
     * a function checked as written) or after reporting an error.
     */
    FnDecl functionValue(Arg a, Type.FnT want, FnDecl owner, Map<Integer, Integer> caps, Map<Integer, Type> types) {
        if (a.expr() instanceof Lambda l) {
            // A closure: the instance of a function that takes it calls it, as a builtin does; a function whose
            // parameter's type is an alias of a function type takes it as a value.
            if (a.mut()) extraMut(a, "a closure is passed without `mut`", null);
            Type.FnT given = closures.check(l);
            if (given == null) return null;
            if (!bindFn(a, "the closure", want, given, owner, caps, types)) return null;
            if (owner != null && !owner.generic()) {
                if (!closures.storable(l.fn, l.span, "this closure")) return null;
                functions.escape(l.fn);
            }
            return l.fn;
        }
        if (a.expr() instanceof FieldAccess fa && fa.target instanceof Name q && lookupLocal(q.name) == null
            && aliasScope(q.name) != null && fns.in(aliasScope(q.name), fa.name) != null) {
            // ns.f: a function of the file imported as ns.
            FnDecl d = fns.in(aliasScope(q.name), fa.name);
            Name n = new Name(fa.span, fa.name);
            Arg plain = new Arg(a.span(), a.mut(), n);
            int saved = ctx.scope;
            ctx.scope = d.scope;
            FnDecl got = functionValue(plain, want, owner, caps, types);
            ctx.scope = saved;
            fa.type = n.type;
            return got;
        }
        if (!(a.expr() instanceof Name n) || lookupLocal(n.name) != null && boundFunction(lookupLocal(n.name)) == null
            && lookupLocal(n.name).type instanceof Type.FnT) {
            // A function value, known only when it runs: its type must be the parameter's, as written.
            if (a.mut()) extraMut(a, "a function is passed without `mut`", null);
            Type t = expr(a.expr(), Type.hasTypeVar(want) || Type.hasAnyCapacity(want) ? null : want);
            if (Type.isError(t)) return null;
            if (!(t instanceof Type.FnT given)) {
                diags.error(Code.E0201, a.span(), "expected a function of type " + want + ", found " + t,
                    "pass a function by its name: f(is_even), where fn is_even(x: i64) -> bool");
                return null;
            }
            if (!bindFn(a, exprText(a.expr()), want, given, owner, caps, types)) return null;
            if (ctx.routine != null) ctx.routine.dynamicCalls.add(given);
            return DYNAMIC;
        }
        if (a.mut()) extraMut(a, "a function is passed by its name, without `mut`", null);
        Type.FnT given;
        FnDecl fn = null;
        LocalVar lv = lookupLocal(n.name);
        if (lv != null) {
            if (!(lv.type instanceof Type.FnT ft)) {
                diags.error(Code.E0201, a.span(), "expected a function of type " + want + ", found " + lv.type + " `" + n.name + "`");
                return null;
            }
            n.local = lv;
            given = ft;
            fn = boundFunction(lv);
        } else {
            FnDecl d = fns.get(n.name);
            visible(d, n.span);
            if (d == null) {
                Builtin b = Builtin.byName(n.name);
                if (b != null) {
                    diags.error(Code.E0201, a.span(), "a builtin cannot be passed as a function",
                        "wrap it in a function of your own: fn my_" + n.name + "(...) { return " + n.name + "(...); }");
                } else {
                    diags.error(Code.E0101, n.span, "unknown function `" + n.name + "`", functionHint(n.name));
                }
                return null;
            }
            functions.signature(d);
            if (d.generic()) {
                diags.error(Code.E0201, a.span(), "`" + d.name + "` takes any capacity, type or function, so it has no single "
                    + "type to pass", "pass a function with fixed types, which may call " + d.name + ": fn " + d.name
                    + "_i64(...) { ... }");
                return null;
            }
            if (d.paramVars.stream().anyMatch(v -> v.byRef)) {
                diags.error(Code.E0201, a.span(), "`" + d.name + "` has `mut` parameters, which a function type cannot have",
                    "pass a function whose parameters are read-only and that returns its result");
                return null;
            }
            List<Type> ps = new ArrayList<>();
            for (LocalVar v : d.paramVars) ps.add(v.type);
            given = new Type.FnT(ps, d.ret);
            fn = d;
        }
        n.type = given;
        a.expr().type = given;
        if (!bindFn(a, n.name, want, given, owner, caps, types)) return null;
        if (lv != null && fn != null && owner != null && !owner.generic()) {
            // A parameter an instance was given a function for, passed on to one whose type is an alias: a value.
            if (!closures.storable(fn, n.span, "`" + n.name + "`, the closure at line " + fn.span.line() + ",")) return null;
            n.local = null;
            n.function = fn;
            functions.escape(fn);
        }
        if (lv == null && owner != null && !owner.generic()) {
            // A parameter whose type is an alias of a function type, `fn apply(f: Op, x: i64)` with `type Op =
            // fn(i64) -> i64;`: the parser makes no copy of `apply` for each function it is given, so the function
            // goes to it as a value, as it would through a variable.
            n.function = fn;
            functions.escape(fn);
        }
        return fn;
    }

    /** Whether the function `name` of type given, passed as a, fits want, binding its type parameters; else E0201. */
    private boolean bindFn(Arg a, String name, Type.FnT want, Type.FnT given, FnDecl owner, Map<Integer, Integer> caps,
                           Map<Integer, Type> types) {
        boolean ok = want.params().size() == given.params().size();
        for (int i = 0; ok && i < want.params().size(); i++) {
            ok = Type.bind(want.params().get(i), given.params().get(i), true, caps, owner, types);
        }
        if (ok && Type.bind(want.ret(), given.ret(), true, caps, owner, types)) return true;
        String hint = a.expr() instanceof Lambda && given.ret() instanceof Type.Void && !(want.ret() instanceof Type.Void)
            ? "write the type of its result: fn(...) -> " + Type.substituteTypes(want.ret(), owner, types) + " => ..." : null;
        diags.error(Code.E0201, a.span(), (a.expr() instanceof Lambda ? "this closure" : "`" + name + "`") + " is " + given + ", but "
            + Type.substituteTypes(want, owner, types) + " is expected", hint);
        return false;
    }

    /**
     * The type an argument is checked against: the parameter's, or for one with `_`s, the type a list or array
     * literal gets from it with its own length in place of the `_`. Other arguments have a type of their own.
     */
    Type argExpected(Type param, Expr arg) {
        if (!Type.hasAnyCapacity(param)) return param;
        if (!isArrayLiteral(arg)) return null;
        return Type.hasTypeVar(param) ? literalExpectedShallow(param, arg) : literalExpected(param, arg);
    }

    /**
     * The type a literal argument is checked as for a parameter with `_`s, before generic type parameters are known:
     * an array literal of elements of a constant type builds the parameter's list, array or set, with the literal's
     * length for a `_`. Null when it cannot tell; the literal then has its own type.
     */
    private static Type literalExpectedShallow(Type param, Expr arg) {
        if (!(arg instanceof ArrayLit a)) return null;
        int n = Math.max(1, a.elems.size());
        return switch (param) {
            // An array has at least one element, so `[]` is never one; the literal then reports that it has no type.
            case Type.ArrayT at when !Type.hasAnyCapacity(at.elem()) ->
                a.elems.isEmpty() ? null : new Type.ArrayT(at.elem(), at.len() < 0 ? a.elems.size() : at.len());
            case Type.ListT lt when !Type.hasAnyCapacity(lt.elem()) -> new Type.ListT(lt.elem(), lt.cap() < 0 ? n : lt.cap());
            case Type.DequeT dq when !Type.hasAnyCapacity(dq.elem()) -> new Type.DequeT(dq.elem(), dq.cap() < 0 ? n : dq.cap());
            case Type.SetT st when !Type.hasAnyCapacity(st.elem()) -> new Type.SetT(st.elem(), st.cap() < 0 ? n : st.cap());
            case Type.MapT mt when a.elems.isEmpty() && !Type.hasAnyCapacity(mt.key()) && !Type.hasAnyCapacity(mt.value()) ->
                new Type.MapT(mt.key(), mt.value(), mt.cap() < 0 ? 1 : mt.cap());
            default -> null;
        };
    }

    /**
     * The type, with constant capacities, that argument {@code arg} is checked as for a parameter of type {@code param}
     * with `_`s and no type parameters. A literal takes the parameter's shape, so that [["a"], ["bc"]] builds a
     * list[list[str[2]; 1]; 2] for a list[list[str[_]; _]; _]; each `_` gets what the literal needs, the longest of its
     * elements, as a typed variable would hold them. Any other argument has its own type. Null when the literal has no
     * such type (`[]` with a `_` in the element type, elements of different shapes): it is then checked on its own.
     */
    private Type literalExpected(Type param, Expr arg) {
        if (!Type.hasAnyCapacity(param)) return param;
        Type shallow = literalExpectedShallow(param, arg);
        if (shallow != null) return shallow;
        if (arg instanceof ArrayLit a && !a.elems.isEmpty()) {
            if (!(param instanceof Type.ListT || param instanceof Type.ArrayT || param instanceof Type.SetT)) return null;
            Type elem = Type.elems(param).get(0);
            Type joined = null;
            for (Expr e : a.elems) {
                Type t = literalExpected(elem, e);
                joined = t == null ? null : joined == null ? t : join(joined, t);
                if (joined == null) return null;
            }
            int n = a.elems.size();
            // An array of another length is reported by the literal, checked on its own.
            if (param instanceof Type.ArrayT at && at.len() >= 0 && at.len() != n) return null;
            Type joinedElem = joined;
            return Type.map(param, e -> joinedElem, c -> c < 0 ? n : c);
        }
        if (arg instanceof TupleLit tl && param instanceof Type.TupleT tt && tt.elems().size() == tl.elems.size()) {
            List<Type> elems = new ArrayList<>();
            for (int i = 0; i < tl.elems.size(); i++) {
                Type t = literalExpected(tt.elems().get(i), tl.elems.get(i));
                if (t == null) return null;
                elems.add(t);
            }
            return new Type.TupleT(elems);
        }
        if (isArrayLiteral(arg)) return null;
        // Any other value, a variable or a str literal: its own type, worked out quietly, as it is checked again.
        Diagnostics saved = diags;
        diags = new Diagnostics(saved.source());
        try {
            Type t = expr(arg, null);
            return Type.isError(t) ? null : t;
        } finally {
            diags = saved;
        }
    }

    /** The type that holds values of both {@code a} and {@code b}, of one shape with other capacities; null if none. */
    private static Type join(Type a, Type b) {
        if (a.equals(b)) return a;
        return switch (a) {
            case Type.Str s when b instanceof Type.Str t -> new Type.Str(Math.max(s.cap(), t.cap()));
            case Type.ListT l when b instanceof Type.ListT m -> {
                Type e = join(l.elem(), m.elem());
                yield e == null ? null : new Type.ListT(e, Math.max(l.cap(), m.cap()));
            }
            case Type.SetT l when b instanceof Type.SetT m -> {
                Type e = join(l.elem(), m.elem());
                yield e == null ? null : new Type.SetT(e, Math.max(l.cap(), m.cap()));
            }
            case Type.ArrayT l when b instanceof Type.ArrayT m && l.len() == m.len() -> {
                Type e = join(l.elem(), m.elem());
                yield e == null ? null : new Type.ArrayT(e, l.len());
            }
            case Type.TupleT l when b instanceof Type.TupleT m && l.elems().size() == m.elems().size() -> {
                List<Type> elems = new ArrayList<>();
                for (int i = 0; i < l.elems().size(); i++) {
                    Type e = join(l.elems().get(i), m.elems().get(i));
                    if (e == null) yield null;
                    elems.add(e);
                }
                yield new Type.TupleT(elems);
            }
            default -> null;
        };
    }

    /** How many `_`s the parameters' types of {@code f} have. */
    static int anyCapacities(FnDecl f) {
        int n = 0;
        for (LocalVar p : f.paramVars) n = Math.max(n, anyCapacities(p.type));
        return n;
    }

    /** One more than the highest index of a `_` in {@code t}, or 0. */
    static int anyCapacities(Type t) {
        return switch (t) {
            case Type.Str s -> Math.max(0, -s.cap());
            case Type.ListT l -> Math.max(Math.max(0, -l.cap()), anyCapacities(l.elem()));
            case Type.ArrayT a -> Math.max(Math.max(0, -a.len()), anyCapacities(a.elem()));
            case Type.TupleT tt -> tt.elems().stream().mapToInt(Checker::anyCapacities).max().orElse(0);
            case Type.MapT m -> Math.max(Math.max(0, -m.cap()), Math.max(anyCapacities(m.key()), anyCapacities(m.value())));
            case Type.SetT st -> Math.max(Math.max(0, -st.cap()), anyCapacities(st.elem()));
            case Type.DequeT d -> Math.max(Math.max(0, -d.cap()), anyCapacities(d.elem()));
            default -> 0;
        };
    }

    /** Functions that take any capacity, instantiated but not yet checked (see {@link #instance}). */
    private final List<FnDecl> pendingInstances = new ArrayList<>();

    /**
     * The copy of {@code g}, a function with `_`s in its parameters' types, for the capacities {@code caps}:
     * made on its first call with them, and checked later, after every function of the program. The interpreter,
     * the memory bound and the C backend see only instances, all of whose types are known.
     */
    FnDecl instance(FnDecl g, List<Integer> caps, List<Type> typeArgs, List<FnDecl> fnArgs) {
        List<Object> key = new ArrayList<>(caps);
        key.add("types");
        key.addAll(typeArgs);
        key.add("functions");
        for (FnDecl fa : fnArgs) key.add(fa == null ? "-" : fa);
        FnDecl inst = g.instances.get(key);
        if (inst != null) return inst;
        inst = g.copy.get();
        inst.origin = g;
        inst.capacities = List.copyOf(caps);
        inst.typeArgs = List.copyOf(typeArgs);
        inst.scope = g.scope;
        inst.fnArgs = java.util.Collections.unmodifiableList(new ArrayList<>(fnArgs));
        inst.doc = g.doc;
        g.instances.put(key, inst);
        // What the signature reports, it reported for `g` already.
        Diagnostics saved = diags;
        diags = new Diagnostics(saved.source());
        functions.signature(inst);
        diags = saved;
        pendingInstances.add(inst);
        return inst;
    }

    /**
     * Checks the instances made so far, and those they make in turn. An instance has the code of a function
     * that checked without errors, so it has none either; one that turns up all the same is reported.
     */
    private void checkInstances(Set<FnDecl> failed) {
        while (!pendingInstances.isEmpty()) {
            FnDecl inst = pendingInstances.remove(0);
            if (failed.contains(inst.origin)) continue;
            Diagnostics saved = diags;
            diags = new Diagnostics(saved.source());
            functions.body(inst);
            Diagnostics found = diags;
            diags = saved;
            for (Diagnostic d : found.all()) {
                if (d.code().isWarning()) continue;
                diags.add(d.code(), d.span(), d.message() + " (in " + instanceLabel(inst) + ")", d.hint());
            }
        }
    }

    /** How an instance is named in messages and the memory report: lookup(list[Entry; 64], str[1024]). */
    static String instanceLabel(FnDecl f) {
        List<String> ps = new ArrayList<>();
        for (int i = 0; i < f.paramVars.size(); i++) {
            FnDecl given = i < f.fnArgs.size() ? f.fnArgs.get(i) : null;
            ps.add(given != null ? given.name : f.paramVars.get(i).type.toString());
        }
        return f.name + "(" + String.join(", ", ps) + ")";
    }

    private String functionHint(String name) {
        // Names of builtins never get here: they are calls of the builtin (or E0108 when declared).
        String hint = FunctionHints.forName(name);
        if (hint != null) return hint;
        List<String> names = new ArrayList<>(fns.keySet());
        for (Builtin b : Builtin.values()) names.add(b.name);
        names.addAll(structs.keySet());
        return didYouMean(name, names);
    }

    String signatureText(FnDecl f) {
        List<String> ps = new ArrayList<>();
        for (int i = 0; i < f.params.size(); i++) {
            LocalVar v = f.paramVars.get(i);
            ConstDecl d = i < f.defaults.size() ? f.defaults.get(i) : null;
            ps.add(v.name + ": " + (v.byRef ? "mut " : "") + v.type + (d == null ? "" : " = " + exprText(d.init)));
        }
        String ret = f.ret instanceof Type.Void ? "" : " -> " + f.ret;
        return "fn " + f.name + "(" + String.join(", ", ps) + ")" + ret;
    }

    /**
     * `let x = e;`: a let or var without its type (E0219). The value is checked on its own, and where that gives it a
     * type that is the one meant, the diagnostic writes it in; a str or collection literal does not say what capacity
     * the variable needs, so it only asks for one. Returns the type the variable then has, so the rest is checked too.
     */
    Type missingType(boolean mutable, String name, Span nameSpan, Expr init) {
        int mark = diags.mark();
        Type it = expr(init, null);
        // `let xs = [];`: that its type cannot be inferred is this diagnostic's to say.
        diags.dropSince(mark, Code.E0216);
        // A capacity that a literal set says nothing of what the variable is to hold: `to_upper("abc")` is a str[3].
        boolean known = diags.mark() == mark && !Type.isError(it) && !(it instanceof Type.Void)
            && !(it.toString().contains("[") && sizedByLiteral(init));
        String kw = mutable ? "var" : "let";
        String message = "`" + kw + " " + name + "` needs a type: ALang does not infer the types of variables";
        Span at = new Span(nameSpan.line(), nameSpan.col(), nameSpan.length(), nameSpan.file());
        if (known) {
            Span after = new Span(nameSpan.line(), nameSpan.col() + nameSpan.length(), 0, nameSpan.file());
            diags.fixable(Code.E0219, at, message, "the value is of type " + it + ": " + kw + " " + name + ": " + it + " = "
                + exprText(init) + ";", List.of(new Edit(after, ": " + it)));
            return it;
        }
        String decl = kw + " " + name + ": ";
        String value = " = " + exprText(init) + ";";
        String hint = init instanceof StrLit
            ? "give it the most bytes it will hold: " + decl + "str[64]" + value
            : init instanceof ArrayLit || init instanceof Repeat
            ? "give it its element type and capacity, e.g. " + decl + "list[i64; 16]" + value
            : diags.mark() == mark && !Type.isError(it) && !(it instanceof Type.Void)
            ? "the value is of type " + it + ", sized by a literal in it; write the type with the capacity the variable "
                + "needs: " + decl + it + value
            : "write its type: " + decl + "T" + value;
        return error(Code.E0219, at, message, hint);
    }

    /**
     * The fix of E0215: `if not try_split(mut parts, s, ',') { }` becomes `let ok1: bool = try_split(mut parts, s, ',');`
     * on a line of its own, then `if not ok1 { }`. Only where the call is the first thing the statement evaluates, so
     * that moving it ahead changes no order, and where the statement starts its line; otherwise none.
     */
    private List<Edit> hoist(Call c, Type result) {
        Stmt s = ctx.stmt;
        // `len(mut s)` needs its `mut` removed (E0207), not the call moved.
        if (s == null || result instanceof Type.Void || Type.isError(result) || c.span.file() != s.span.file()
            || c.builtin != null && !c.builtin.modifiesFirst()
            || !evaluatedFirst(c, firstExpr(s))) {
            return List.of();
        }
        alang.diag.Source src = s.span.file() == null ? diags.source() : s.span.file();
        String line = src.line(s.span.line());
        String indent = line.substring(0, line.length() - line.stripLeading().length());
        if (indent.codePointCount(0, indent.length()) != s.span.col() - 1) return List.of();
        String name = freshName(src.text, c.builtin == Builtin.TRY_SPLIT || c.builtin == Builtin.TRY_WORDS ? "ok" : "value");
        Span start = new Span(s.span.line(), s.span.col(), 0, s.span.file());
        return List.of(new Edit(start, "let " + name + ": " + result + " = " + exprText(c) + ";\n" + indent),
            new Edit(c.span, name));
    }

    /** The expression that a statement evaluates first, or null where none is safe to move a call ahead of. */
    private static Expr firstExpr(Stmt s) {
        return switch (s) {
            case Let l -> l.init;
            case Destructure d -> d.init;
            case Return r -> r.value;
            case ExprStmt e -> e.expr;
            case Assert a -> a.cond;
            case If i -> i.conds.get(0);
            case Match m -> m.subject;
            default -> null;
        };
    }

    /** Whether {@code target} is what evaluating {@code e} starts with: nothing that could print or trap comes first. */
    private static boolean evaluatedFirst(Expr target, Expr e) {
        while (e != null) {
            if (e == target) return true;
            e = switch (e) {
                case Unary u -> u.operand;
                // A literal does nothing when evaluated: `1 + pop(mut s)`, `print("top: ", pop(mut s))`.
                case Binary b -> isLiteral(b.left) && b.op != BinOp.AND && b.op != BinOp.OR ? b.right : b.left;
                case Call c -> c.args.stream().map(Arg::expr).filter(a -> !isLiteral(a)).findFirst().orElse(null);
                case FieldAccess f -> f.target;
                case Convert c -> c.arg;
                case Resize r -> r.arg;
                case Try t -> t.inner;
                default -> null;
            };
        }
        return false;
    }

    private static boolean isLiteral(Expr e) {
        return e instanceof IntLit || e instanceof FloatLit || e instanceof StrLit || e instanceof BoolLit;
    }

    /** The names that E0215 fixes and hints have used, so that two of them in one round do not name the same one. */
    private final Set<String> hoistedNames = new HashSet<>();

    /**
     * A name that occurs nowhere in {@code text}, so it is new in the function, and that no other E0215 of this round
     * has used: {@code base}, else base2, base3...
     */
    String freshName(String text, String base) {
        for (int i = 1; ; i++) {
            String name = i == 1 ? base : base + i;
            if (!hoistedNames.contains(name) && !java.util.regex.Pattern.compile("\\b" + name + "\\b").matcher(text).find()) {
                hoistedNames.add(name);
                return name;
            }
        }
    }

    void checkMutCallPosition(Call c, Type result) {
        if (c.hasMutArg() && ctx.mutCallAllowed != c) {
            List<Edit> fix = hoist(c, result);
            // Without a fix, the hint still names a variable the function does not declare already, nor another
            // hint or fix of this round: two calls in one statement are not both told to store into `value2`.
            String name = fix.isEmpty()
                ? freshName((c.span.file() == null ? diags.source() : c.span.file()).text, "value")
                : fix.get(1).replacement();
            String hint = result instanceof Type.Void || Type.isError(result)
                ? "make it a separate statement: " + exprText(c) + ";"
                : "store the result first: let " + name + ": " + result + " = " + exprText(c) + "; then use `" + name + "`";
            diags.fixable(Code.E0215, c.span, "a call with `mut` arguments must be its own statement or the whole "
                + "right-hand side of let/var/assignment/return", hint, fix);
        }
    }

    /** Checks a `mut` argument: it must be a mutable place. Returns its type. */
    Type mutPlace(Expr place) {
        Name root = rootName(place);
        if (root == null) {
            expr(place, null);
            return Type.ERROR;
        }
        LocalVar v = lookupLocal(root.name);
        int before = diags.errorCount();
        Type t = expr(place, null);
        if (v == null) {
            if (consts.containsKey(root.name)) {
                diags.error(Code.E0205, root.span, "a constant cannot be passed as `mut`",
                    "copy it into a variable first: var x: T = " + root.name + ";");
            } else if (diags.errorCount() == before) {
                // An enum variant such as Color.Red type-checks as a value, but it is not storage.
                diags.error(Code.E0206, place.span, "`" + exprText(place) + "` is not a variable and cannot be passed as `mut`",
                    "copy it into a variable first: var x: " + t + " = " + exprText(place) + ";");
            }
            return Type.ERROR;
        }
        if (!v.mutable) {
            diags.error(Code.E0205, root.span, "`" + v.name + "` is immutable and cannot be passed as `mut`",
                statements.immutableHint(v, place));
        }
        return t;
    }

    static Name rootName(Expr e) {
        while (true) {
            switch (e) {
                case Name n -> {
                    return n;
                }
                case FieldAccess f -> e = f.target;
                case Index i -> e = i.target;
                default -> {
                    return null;
                }
            }
        }
    }

    /**
     * A variable passed as `mut` must not appear in any other argument of the same call that is an
     * aggregate or is itself `mut`: the callee could see it change while it reads it (the C backend passes
     * a read-only aggregate by address), or change it through two parameters, as swap(mut xs[i], mut xs[j])
     * does when i == j. A read-only number or bool is a copy made before the call, so
     * remove(mut xs, len(xs) - 1) is fine; a `mut` one is a reference, not a copy.
     */
    private void checkAliasing(List<Arg> args) {
        checkAliasing(args, null);
    }

    /** {@link #checkAliasing(List)}, with {@code twiceHint} (if not null) as the hint for a variable passed as `mut` twice. */
    private void checkAliasing(List<Arg> args, String twiceHint) {
        for (int i = 0; i < args.size(); i++) {
            Arg a = args.get(i);
            if (!a.mut()) continue;
            Name root = rootName(a.expr());
            if (root == null || root.local == null) continue;
            for (int j = 0; j < args.size(); j++) {
                Arg b = args.get(j);
                Expr other = b.expr();
                boolean copied = !b.mut() && other.type instanceof Type.Prim;
                if (j == i || copied || !mentions(other, root.local)) continue;
                Name otherRoot = b.mut() ? rootName(other) : null;
                if (otherRoot != null && otherRoot.local == root.local) {
                    String place = exprText(other);
                    diags.error(Code.E0208, b.span(), "`" + root.name + "` is passed as `mut` twice in the same call",
                        twiceHint != null ? twiceHint : "the function could change one value through two parameters; copy one into a variable, pass "
                            + "that, and store it back after the call: var copy: " + other.type + " = " + place
                            + "; pass `mut copy` instead of `mut " + place + "`; then " + place + " = copy;");
                } else {
                    diags.error(Code.E0208, b.span(), "`" + root.name + "` is passed as `mut` and also used in "
                        + "another argument of the same call",
                        "copy the value into a separate variable first, then pass the copy");
                }
                return;
            }
        }
    }

/** Whether a capacity in the type of {@code e} may come from a str or collection literal rather than a declared type. */
    private static boolean sizedByLiteral(Expr e) {
        return switch (e) {
            case StrLit s -> true;
            case ArrayLit a -> true;
            case Repeat r -> true;
            case Resize r -> false;
            case Call c -> c.args.stream().anyMatch(a -> sizedByLiteral(a.expr()));
            case VariantCall c -> c.args.stream().anyMatch(a -> sizedByLiteral(a.expr()));
            case StructLit s -> s.fields.stream().anyMatch(f -> sizedByLiteral(f.value()));
            case Unary u -> sizedByLiteral(u.operand);
            case Binary b -> sizedByLiteral(b.left) || sizedByLiteral(b.right);
            case IfExpr i -> sizedByLiteral(i.then) || sizedByLiteral(i.otherwise);
            case MatchExpr m -> m.arms.stream().anyMatch(a -> sizedByLiteral(a.value()));
            case TupleLit t -> t.elems.stream().anyMatch(Checker::sizedByLiteral);
            case SliceExpr s -> sizedByLiteral(s.target);
            default -> false;
        };
    }

    private static boolean mentions(Expr e, LocalVar v) {
        return switch (e) {
            case Name n -> n.local == v;
            // A closure reads a copy of each variable it names.
            case Lambda l -> l.fn.captures.containsValue(v);
            // A repeat count is a constant.
            case Repeat r -> mentions(r.value, v);
            default -> e.parts().stream().anyMatch(x -> mentions(x, v));
        };
    }

    /**
     * `e?`: the value in e, an Option or a Result, which returns its Option.None or Result.Err from the function: one that
     * returns an Option for an Option, or a Result whose error type takes e's for a Result.
     */
    private Type tryExpr(Try t) {
        // `let v: T = f(mut xs)?;`: the call is the whole of what is stored, as far as `mut` goes.
        if (ctx.mutCallAllowed == t) ctx.mutCallAllowed = t.inner;
        Type it = expr(t.inner, null);
        if (Type.isError(it)) return Type.ERROR;
        int k = fallible(it);
        if (k == 0) {
            return error(Code.E0310, t.span, "`?` needs an Option or a Result, found " + it,
                "`?` takes the value out of an Option.Some or a Result.Ok, and returns an Option.None or Result.Err");
        }
        Type inner = successType(it);
        String kind = k == 1 ? "an Option" : "a Result";
        FnDecl f = ctx.fn;
        String where = f == null || ctx.routine instanceof TestDecl ? "a test" : ctx.inContract ? "a requires or ensures clause"
            : ctx.defaultOf != null ? "a default value" : null;
        if (where != null) {
            diags.error(Code.E0310, t.span, "`?` cannot be used in " + where + ": there is no function to return from",
                k == 1 ? "match it: if let Option.Some(v) = " + exprText(t.inner) + " { }, or unwrap_or(" + exprText(t.inner) + ", default)"
                    : "match it: match " + exprText(t.inner) + " { Result.Ok(v) => { } Result.Err(e) => { } }");
            return inner;
        }
        int rk = fallible(f.ret);
        if (Type.isError(f.ret)) return inner;
        if (rk != k) {
            String handle = k == 1 ? "handle the None: unwrap_or(" + exprText(t.inner) + ", default), or "
                + "if let Option.Some(v) = " + exprText(t.inner) + " { }" : "match the Result here: match " + exprText(t.inner)
                + " { Result.Ok(v) => { } Result.Err(e) => { } }";
            boolean main = f.name.equals("main") && f.origin == null;
            diags.error(Code.E0310, t.span, "`?` on " + kind + " returns its " + (k == 1 ? "Option.None" : "Result.Err")
                + ", but `" + f.name + "` returns " + (f.ret instanceof Type.Void ? "nothing" : f.ret),
                main ? handle : "make `" + f.name + "` return " + kind + ", or " + handle);
            return inner;
        }
        if (k == 2) {
            Type err = ((Type.EnumT) it).decl().variants.get(1).payload.get(0);
            Type want = ((Type.EnumT) f.ret).decl().variants.get(1).payload.get(0);
            if (!Type.assignable(err, want)) {
                diags.error(Code.E0310, t.span, "`?` returns the error, a " + err + ", but `" + f.name + "` returns errors of type "
                    + want, "convert it with a match: match " + exprText(t.inner) + " { Result.Ok(v) => { ... } Result.Err(e) => { "
                    + "return Result.Err(...); } }");
                return inner;
            }
        }
        t.ret = f.ret;
        return inner;
    }

    /** 1 if t is an Option, 2 if it is a Result, otherwise 0. */
    int fallible(Type t) {
        if (!(t instanceof Type.EnumT et)) return 0;
        Item o = Ast.origin(et.decl());
        return o == enums.get("Option") ? 1 : o == enums.get("Result") ? 2 : 0;
    }

    /** The T of an Option<T> or a Result<T, E>: what Option.Some or Result.Ok holds; null for any other type. */
    Type successType(Type t) {
        int k = fallible(t);
        if (k == 0) return null;
        return ((Type.EnumT) t).decl().variants.get(k == 1 ? 1 : 0).payload.get(0);
    }

    /** E0802: code that would open a Secret<T> other than with declassify, or make one other than with seal. */
    void sealedSecret(Span at, String what) {
        diags.error(Code.E0802, at, what, "make a secret with seal(x), and read one, where that is intended, with declassify(s)");
    }

    /**
     * E0801 for each argument of a builtin that holds a secret, unless the builtin only moves values (see
     * {@link BuiltinCalls#takesSecrets}): print, append, to_json, ==, sort, hash and the rest would let the secret, or something of it,
     * be seen. A sort_by_key whose key holds a secret orders by it. The errors since {@code mark} about such an argument
     * having another type than the builtin wants are dropped: that it is secret is what matters.
     */
    private void secretArgs(Call c, Builtin b, int mark) {
        if (BuiltinCalls.takesSecrets(b, c.args.size())) {
            if (b == Builtin.SORT_BY_KEY && c.args.size() == 2 && c.args.get(1).expr().type instanceof Type.FnT ft
                && Type.holdsSecret(ft.ret())) {
                diags.error(Code.E0801, c.args.get(1).span(), "sort_by_key() would order by the secret in the key "
                    + ft.ret(), "secrets have no order; sort by a key that is not secret");
            }
            return;
        }
        for (Arg a : c.args) {
            Type t = a.expr().type;
            if (t == null || !Type.holdsSecret(t)) continue;
            String what = Type.isSecret(t) ? "the secret `" + exprText(a.expr()) + "`" : "`" + exprText(a.expr()) + "`, which holds a secret";
            String hint = switch (b) {
                case PRINT, APPEND, ASSERT_EQ, TO_JSON, PANIC, CONCAT -> "a secret is never written out: pass it on to a host fn that takes a "
                    + "Secret<T>, check it with secret_eq(a, b), or sign with it: hmac_sha256(key, data)";
                default -> "a secret can be stored, copied and passed on, and used by secret_eq and hmac_sha256; where reading it "
                    + "is intended, take its value with declassify(s)";
            };
            // That it is secret says more than that the builtin wants another type.
            diags.dropSince(mark, Code.E0203, a.span());
            diags.dropSince(mark, Code.E0201, a.span());
            diags.error(Code.E0801, a.span(), (c.fstring ? "the f-string" : b.name + "()") + " would reveal " + what + " (" + t + ")", hint);
        }
    }

    /** E0207 for a plain argument of a `mut` parameter; where it is a place, the fix writes `mut` before it. */
    void missingMut(Arg a, String message, String hint) {
        Span at = a.span();
        List<Edit> fix = a.expr().isPlace() ? List.of(new Edit(new Span(at.line(), at.col(), 0, at.file()), "mut ")) : List.of();
        diags.fixable(Code.E0207, at, message, hint, fix);
    }

    /** E0207 for `mut` on a read-only argument; the fix deletes it. */
    void extraMut(Arg a, String message, String hint) {
        Span at = a.span();
        Span value = a.expr().span;
        List<Edit> fix = value.line() == at.line() && value.col() > at.col()
            ? List.of(new Edit(new Span(at.line(), at.col(), value.col() - at.col(), at.file()), "")) : List.of();
        diags.fixable(Code.E0207, at, message, hint, fix);
    }

    void noMut(Arg... as) {
        for (Arg a : as) if (a.mut()) extraMut(a, "this argument is not modified; remove `mut`", null);
    }

    /** Checks an argument that is only read: no `mut`, and its expression against {@code hint}. */
    Type value(Arg a, Type hint) {
        noMut(a);
        return expr(a.expr(), hint);
    }

    /** Whether `name(...)` takes its first argument as `mut`: push, pop, clear, append, or a function declared so. */
    boolean modifiesFirstArgument(String name) {
        Builtin b = Builtin.byName(name);
        if (b != null) return b.modifiesFirst();
        FnDecl f = fns.get(name);
        return f != null && !f.params.isEmpty() && f.params.get(0).mut();
    }

    private Type variantCall(VariantCall v, Type expected) {
        EnumDecl d;
        if (v.asValueCall != null) return expr(v.asValueCall, expected);
        // s.f(x) or p.s.f(x): a call of the function value in a field.
        Expr holder = v.qualifier != null && aliasScope(v.qualifier) == null && lookupLocal(v.qualifier) != null
            ? new FieldAccess(v.span, new Name(v.span, v.qualifier), v.enumName, v.span)
            : v.qualifier == null && lookupLocal(v.enumName) != null ? new Name(v.span, v.enumName) : null;
        if (holder != null && functions.fieldType(holder, v.variantName) instanceof Type.FnT) {
            v.asValueCall = new CallValue(v.span, new FieldAccess(v.span, holder, v.variantName, v.span), v.args);
            return expr(v.asValueCall, expected);
        }
        if (v.qualifier != null && aliasScope(v.qualifier) == null
            && (lookupLocal(v.qualifier) != null || consts.containsKey(v.qualifier))) {
            // p.xs.len(), a method called on a field of a variable, reads as ns.Enum.Variant(...) with p as ns.
            String receiver = v.qualifier + "." + v.enumName;
            Span at = exprText(v).startsWith(receiver) ? new Span(v.span.line(), v.span.col(), receiver.length(), v.span.file()) : v.span;
            Type t = expr(new FieldAccess(at, new Name(at, v.qualifier), v.enumName, at), null);
            for (Arg a : v.args) expr(a.expr(), null);
            if (!Type.isError(t)) noMethods(v, receiver, t);
            return Type.ERROR;
        }
        if (v.qualifier != null) {
            Integer s = qualifierScope(v.qualifier, v.span);
            d = s == null ? null : enums.in(s, v.enumName);
            if (d == null) {
                for (Arg a : v.args) expr(a.expr(), null);
                if (s != null) diags.error(Code.E0103, v.span, "`" + v.qualifier + "` has no enum `" + v.enumName + "`");
                return Type.ERROR;
            }
        } else if (lookupLocal(v.enumName) == null && !consts.containsKey(v.enumName) && !enums.containsKey(v.enumName)
            && aliasScope(v.enumName) != null) {
            // ns.f(args): a function of the file imported as ns; or ns.UserId(x), of a distinct type of that file.
            FnDecl f = fns.in(aliasScope(v.enumName), v.variantName);
            TypeAlias da = aliases.in(aliasScope(v.enumName), v.variantName);
            if (f == null && da != null && da.distinct) {
                v.asCall = new Call(v.span, v.variantName, v.span, v.args);
                Type t = distinctCall(v.asCall, da, new NamedRef(v.span, v.variantName, v.enumName, List.of()));
                v.asCall.type = t;
                return t;
            }
            if (f == null) {
                for (Arg a : v.args) expr(a.expr(), null);
                return error(Code.E0102, v.span, "`" + v.enumName + "` has no function `" + v.variantName + "`");
            }
            visible(f, v.span);
            v.asCall = new Call(v.span, v.variantName, v.span, v.args);
            ctx.mutCallAllowed = ctx.mutCallAllowed == v ? v.asCall : ctx.mutCallAllowed;
            Type t = callFunction(v.asCall, f);
            v.asCall.type = t;
            return t;
        } else {
            d = enums.get(v.enumName);
        }
        visible(d, v.span);
        if (d == null) {
            for (Arg a : v.args) expr(a.expr(), null);
            if (lookupLocal(v.enumName) != null || consts.containsKey(v.enumName)) {
                LocalVar target = lookupLocal(v.enumName);
                noMethods(v, v.enumName, target == null ? null : target.type);
            } else {
                diags.error(Code.E0103, v.span, "unknown enum `" + v.enumName + "`",
                    didYouMean(v.enumName, new ArrayList<>(enums.keySet())));
            }
            return Type.ERROR;
        }
        v.enumDecl = d;
        Variant variant = d.variant(v.variantName);
        if (variant == null) {
            for (Arg a : v.args) expr(a.expr(), null);
            return error(Code.E0107, v.span, "enum `" + d.name + "` has no variant `" + v.variantName + "`",
                didYouMean(v.variantName, Statements.variantNames(d)));
        }
        v.variant = variant;
        if (v.args.size() != variant.payload.size()) {
            for (Arg a : v.args) expr(a.expr(), null);
            String hint = variant.payload.isEmpty() ? "write " + d.name + "." + variant.name + " without parentheses"
                : "write " + d.name + "." + variant.name + "(" + joinTypes(variant.payload) + ")";
            diags.error(Code.E0204, v.span, d.name + "." + variant.name + " takes " + variant.payload.size()
                + " value(s) but " + v.args.size() + " were given", hint);
            return d.generics.generic() ? Type.ERROR : new Type.EnumT(d);
        }
        for (Arg a : v.args) noMut(a);
        boolean checked = false;
        if (d.generics.generic()) {
            // Option.Some(x): the instance the expected type names, else the one the payload's types make.
            EnumDecl inst = expected instanceof Type.EnumT et && Ast.origin(et.decl()) == d && ownTypeVarsOnly(expected) ? et.decl() : null;
            if (inst == null) {
                List<Type> args = inferTypeArgs(d, v.args.stream().map(Arg::expr).toList(), variant.payload, v.span);
                if (args == null) return Type.ERROR;
                Item made = instantiate(d, args);
                if (made == null) return Type.ERROR;
                inst = (EnumDecl) made;
                checked = true;
            }
            d = inst;
            v.enumDecl = d;
            variant = d.variant(v.variantName);
            v.variant = variant;
        }
        for (int i = 0; i < v.args.size(); i++) {
            Arg a = v.args.get(i);
            Type pt = variant.payload.get(i);
            Type at = checked ? a.expr().type : expr(a.expr(), pt);
            requireAssignable(a.expr(), at, pt);
        }
        return new Type.EnumT(d);
    }

    /** f, Enum.Variant (written after {@code prefix}, an import's name and a dot, or nothing): a variant with no values. */
    private Type variantRef(FieldAccess f, EnumDecl d, String prefix, Type expected) {
        Variant v = d.variant(f.name);
        if (v == null) {
            return error(Code.E0107, f.nameSpan, "enum `" + d.name + "` has no variant `" + f.name + "`", didYouMean(f.name, Statements.variantNames(d)));
        }
        if (!v.payload.isEmpty()) {
            diags.error(Code.E0204, f.span, d.name + "." + v.name + " needs " + v.payload.size() + " value(s)",
                "write " + prefix + d.name + "." + v.name + "(" + joinTypes(v.payload) + ")");
        }
        return unitVariant(f, d, v, expected);
    }

    /**
     * `Enum.Variant` without a payload, as a value: of an enum with type parameters, the instance the expected type
     * names, as nothing else says what they stand for (E0216).
     */
    private Type unitVariant(FieldAccess f, EnumDecl d, Variant v, Type expected) {
        if (d.generics.generic()) {
            if (!(expected instanceof Type.EnumT et && Ast.origin(et.decl()) == d && ownTypeVarsOnly(expected))) {
                String ps = String.join(", ", d.generics.params.stream().map(p -> "`" + p + "`").toList());
                return error(Code.E0216, f.span, "cannot tell what type" + (d.generics.params.size() > 1 ? "s " : " ") + ps + " of `"
                    + d.name + "` stand" + (d.generics.params.size() > 1 ? "" : "s") + " for here",
                    "give the value a type: let x: " + d.name + "<" + String.join(", ", java.util.Collections.nCopies(d.generics.params.size(),
                        "i64")) + "> = " + exprText(f) + ";, or compare it with a value that has one");
            }
            d = et.decl();
            v = d.variant(v.name);
        }
        f.variant = v;
        return new Type.EnumT(d);
    }

    /**
     * Whether every type variable in {@code t} is a type parameter of the function being checked: a type the code here
     * can build a value of. A parameter of a function being called is not: a call works it out from its arguments.
     */
    private boolean ownTypeVarsOnly(Type t) {
        if (!Type.hasTypeVar(t)) return true;
        Object own = ctx.fn == null ? null : ctx.fn.origin != null ? ctx.fn.origin : ctx.fn;
        return typeVarsOwnedBy(t, own);
    }

    private static boolean typeVarsOwnedBy(Type t, Object owner) {
        return t instanceof Type.TypeVar v ? v.owner() == owner : Type.parts(t).stream().allMatch(e -> typeVarsOwnedBy(e, owner));
    }

    /**
     * What the type parameters of {@code d} stand for in a value built from {@code values}, the fields or payload whose
     * types in d are {@code declared}: each value is checked, those with types of their own first, so that a literal
     * takes the type another value gave a parameter, and the first value whose type gives a parameter fixes it. Null
     * after reporting a value that does not fit, or a parameter no value says (E0216).
     */
    private List<Type> inferTypeArgs(Item d, List<Expr> values, List<Type> declared, Span at) {
        Generics g = Ast.generics(d);
        Map<Integer, Integer> caps = new HashMap<>();
        Map<Integer, Type> types = new HashMap<>();
        int before = diags.errorCount();
        boolean[] done = new boolean[values.size()];
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; i < values.size(); i++) {
                Expr e = values.get(i);
                if (done[i] || pass == 0 && contextTyped(e)) continue;
                done[i] = true;
                Type want = Type.substituteTypes(declared.get(i), d, types);
                if (Type.hasTypeVar(want) && !ownTypeVarsOnly(want)) {
                    // A literal says what it would be on its own: [true] makes a list[T; 4]'s T a bool.
                    inferFromLiteral(e, want, d, caps, types);
                    want = Type.substituteTypes(want, d, types);
                }
                Type vt = expr(e, Type.hasTypeVar(want) && !ownTypeVarsOnly(want) ? null : want);
                if (Type.isError(vt)) continue;
                if (!Type.bind(declared.get(i), vt, false, caps, d, types)) mismatch(e, vt, Type.substituteTypes(declared.get(i), d, types));
            }
        }
        if (diags.errorCount() != before) return null;
        List<Type> args = new ArrayList<>();
        for (int i = 0; i < g.params.size(); i++) {
            Type t = types.get(i);
            if (t == null) {
                diags.error(Code.E0216, at, "cannot tell from the values what type `" + g.params.get(i) + "` of `" + d.name
                    + "` stands for", "give the value a type: let x: " + d.name + "<" + String.join(", ",
                        java.util.Collections.nCopies(g.params.size(), "i64")) + "> = ...;");
                return null;
            }
            args.add(t);
        }
        return args;
    }

    /**
     * Whether {@code e} takes its type from where it goes, so it is checked after the values that have types of their
     * own: a number, an array literal, and a value of a struct or enum with type parameters, such as Option.None.
     */
    private boolean contextTyped(Expr e) {
        if (isUntyped(e) || isArrayLiteral(e)) return true;
        return switch (e) {
            case VariantCall v -> v.asCall == null && genericNamed(v.qualifier, v.enumName, enums);
            case FieldAccess f -> f.target instanceof Name n && lookupLocal(n.name) == null && genericNamed(null, n.name, enums)
                || f.target instanceof FieldAccess q && q.target instanceof Name ns && lookupLocal(ns.name) == null
                && aliasScope(ns.name) != null && genericNamed(ns.name, q.name, enums);
            case StructLit st -> genericNamed(st.qualifier, st.name, structs);
            default -> false;
        };
    }

    /**
     * Whether an argument says nothing about the type parameters of the parameter it is passed for: the empty list
     * `[]`, or a variant without a payload of an enum with type parameters, such as `Option.None`.
     */
    private boolean givesNoType(Expr e) {
        return e instanceof ArrayLit a && a.elems.isEmpty() || e instanceof FieldAccess && contextTyped(e);
    }

    /** Whether `Name` or `ns.Name` names a declaration with type parameters in {@code table}. */
    private <T extends Item> boolean genericNamed(String qualifier, String name, Table<T> table) {
        Integer s = qualifier == null ? null : aliasScope(qualifier);
        if (qualifier != null && s == null) return false;
        T d = qualifier == null ? table.get(name) : table.in(s, name);
        return d != null && Ast.generics(d).generic();
    }

    private Type structLit(StructLit s, Type expected) {
        StructDecl d = structOf(s);
        if (d == null) return Type.ERROR;
        if (d.builtin && d.name.equals("Secret")) {
            checkFieldValues(s);
            if (s.base != null) expr(s.base, null);
            sealedSecret(s.span, "a Secret<T> is made only by seal(x), not as a struct value");
            return Type.ERROR;
        }
        Type baseType = s.base == null ? null : structBase(s, d, expected);
        if (Type.isError(baseType)) return Type.ERROR;
        // Whether the fields' values were checked already, to find the instance of a generic struct.
        boolean checked = false;
        if (d.generics.generic()) {
            // Pair(first: 1, second: x): the instance the expected type names, else the one the fields' types make.
            StructDecl inst = expected instanceof Type.StructT et && Ast.origin(et.decl()) == d && ownTypeVarsOnly(expected) ? et.decl() : null;
            if (inst == null && baseType instanceof Type.StructT bt) inst = bt.decl();
            if (inst == null) {
                inst = instanceFromFields(s, d);
                if (inst == null) return Type.ERROR;
                checked = true;
            }
            d = inst;
        }
        s.decl = d;
        int[] order = givenFields(s, d, checked);
        omittedFields(s, d, order);
        s.order = order;
        return new Type.StructT(d);
    }

    /** Checks the values of the fields of {@code s} on their own, for a struct value that has an error. */
    private void checkFieldValues(StructLit s) {
        for (FieldInit f : s.fields) expr(f.value(), null);
    }

    /** The struct that {@code s} builds; or null, reported, when there is no struct of that name. */
    private StructDecl structOf(StructLit s) {
        StructDecl d;
        if (s.qualifier != null) {
            Integer sc = qualifierScope(s.qualifier, s.span);
            d = sc == null ? null : structs.in(sc, s.name);
            if (d == null) {
                checkFieldValues(s);
                if (sc != null) diags.error(Code.E0103, s.span, "`" + s.qualifier + "` has no struct `" + s.name + "`");
                return null;
            }
        } else {
            d = structs.get(s.name);
        }
        visible(d, s.span);
        if (d == null) {
            checkFieldValues(s);
            if (fns.containsKey(s.name) || Builtin.byName(s.name) != null) {
                diags.error(Code.E0213, s.span, "`" + s.name + "` is a function; named arguments are only used to build structs",
                    "pass arguments by position: " + s.name + "(a, b)");
            } else {
                diags.error(Code.E0103, s.span, "unknown struct `" + s.name + "`",
                    didYouMean(s.name, new ArrayList<>(structs.keySet())));
            }
        }
        return d;
    }

    /**
     * The type of the value after `..` in {@code s}, a struct value of {@code d}: P(..base, x: 1) takes the fields
     * it does not give from base. An error, reported, unless base is a {@code d}.
     */
    private Type structBase(StructLit s, StructDecl d, Type expected) {
        // base is read once per field it gives, so it is a variable, a constant or a field of one.
        if (!plainPlace(s.base)) {
            expr(s.base, null);
            diags.error(Code.E0213, s.base.span, "the value after `..` must be a variable, a constant or a field of one",
                "store it first: let base: " + d.name + " = " + exprText(s.base) + "; then " + d.name + "(..base, ...)");
            checkFieldValues(s);
            return Type.ERROR;
        }
        Type baseType = expr(s.base, expected instanceof Type.StructT et && Ast.origin(et.decl()) == d ? expected : null);
        if (Type.isError(baseType)) {
            checkFieldValues(s);
            return Type.ERROR;
        }
        if (!(baseType instanceof Type.StructT bt && Ast.origin(bt.decl()) == d)) {
            diags.error(Code.E0201, s.base.span, "the value after `..` must be a " + d.name + ", found " + baseType);
            checkFieldValues(s);
            return Type.ERROR;
        }
        return baseType;
    }

    /**
     * The instance of generic struct {@code d} that the types of the fields {@code s} gives make, each of them
     * checked; or null, reported, when they make none.
     */
    private StructDecl instanceFromFields(StructLit s, StructDecl d) {
        List<Expr> values = new ArrayList<>();
        List<Type> declared = new ArrayList<>();
        Set<Integer> given = new HashSet<>();
        for (FieldInit fi : s.fields) {
            int idx = d.fieldIndex(fi.name());
            if (idx >= 0 && given.add(idx)) {
                values.add(fi.value());
                declared.add(d.fields.get(idx).type);
            }
        }
        List<Type> args = inferTypeArgs(d, values, declared, s.span);
        Item made = args == null ? null : instantiate(d, args);
        if (made == null) {
            for (FieldInit fi : s.fields) if (!values.contains(fi.value())) expr(fi.value(), null);
            return null;
        }
        return (StructDecl) made;
    }

    /**
     * Checks each field {@code s} gives against its type in {@code d}; returns, for each field of {@code d}, the index
     * in {@code s.fields} of the value given for it, or -1. {@code checked}: the values' types are known already.
     */
    private int[] givenFields(StructLit s, StructDecl d, boolean checked) {
        int[] order = new int[d.fields.size()];
        java.util.Arrays.fill(order, -1);
        for (int i = 0; i < s.fields.size(); i++) {
            FieldInit fi = s.fields.get(i);
            if (fi.name().equals("..")) {
                diags.error(Code.E0213, fi.span(), "a struct value takes its other fields from one value: `..` is given twice");
                expr(fi.value(), null);
                continue;
            }
            int idx = d.fieldIndex(fi.name());
            if (idx < 0) {
                diags.error(Code.E0106, fi.span(), "struct `" + d.name + "` has no field `" + fi.name() + "`",
                    didYouMean(fi.name(), d.fieldNames()));
                expr(fi.value(), null);
                continue;
            }
            if (order[idx] >= 0) {
                diags.error(Code.E0213, fi.span(), "field `" + fi.name() + "` is given twice");
                if (checked) expr(fi.value(), d.fields.get(idx).type);
            }
            boolean first = order[idx] < 0;
            order[idx] = i;
            Type ft = d.fields.get(idx).type;
            Type vt = checked && first ? fi.value().type : expr(fi.value(), ft);
            requireAssignable(fi.value(), vt, ft);
        }
        return order;
    }

    /**
     * Adds to {@code s} a value for each field of {@code d} it leaves out ({@code order[i] < 0}): that field of the
     * value after `..`, else the field's default; reports the fields that have neither.
     */
    private void omittedFields(StructLit s, StructDecl d, int[] order) {
        List<String> missing = new ArrayList<>();
        for (int i = 0; i < order.length; i++) {
            if (order[i] >= 0) continue;
            Field f = d.fields.get(i);
            Expr value;
            if (s.base != null) {
                // The field of the base: added once, so a struct value checked again finds it given.
                value = new FieldAccess(s.base.span, s.base, f.name, s.base.span);
            } else if (f.defConst != null) {
                Name n = new Name(s.span, f.defConst.name);
                n.constant = f.defConst;
                n.type = f.defConst.type;
                value = n;
            } else {
                missing.add(f.name);
                continue;
            }
            s.fields.add(new FieldInit(value.span, f.name, value));
            order[i] = s.fields.size() - 1;
            Type vt = value instanceof Name ? value.type : expr(value, f.type);
            requireAssignable(value, vt, f.type);
        }
        if (!missing.isEmpty()) {
            diags.error(Code.E0213, s.span, "missing field(s) " + String.join(", ", missing) + " in " + d.name + "(...)",
                "every field without a default value must be given: " + String.join(": ..., ", missing) + ": ..."
                    + ", or take the rest from another " + d.name + ": " + d.name + "(..other, ...)");
        }
    }

    /** A variable or constant, or a field of one: what `..` of a struct value may name. */
    private static boolean plainPlace(Expr e) {
        return e instanceof Name || e instanceof FieldAccess f && f.variant == null && plainPlace(f.target);
    }

    private Type convert(Convert c) {
        Type target = Type.prim(c.target);
        Type t = expr(c.arg, null);
        if (Type.isError(t)) return target;
        if (c.target == PrimKind.BOOL) {
            diags.error(Code.E0214, c.span, "nothing converts to bool", "compare instead: x != 0");
            return target;
        }
        if (t instanceof Type.Str) {
            readInPlace(c.arg);
            // i64("42") and f64("2.5") trap unless the text is a decimal integer that fits, or a decimal number
            // that converts exactly; is_int and is_float say so first.
            if (c.target == PrimKind.F32) {
                diags.error(Code.E0214, c.span, "cannot convert " + t + " to f32",
                    "text converts to f64, then to f32: f32(f64(" + exprText(c.arg) + ")), checked with is_float("
                        + exprText(c.arg) + ") first");
            }
            return target;
        }
        if (!(t instanceof Type.Prim)) {
            diags.error(Code.E0214, c.span, "cannot convert " + t + " to " + target,
                "conversions work between numbers, from bool to integers, and from a str to integers and f64");
            return target;
        }
        if (Type.isBool(t) && c.target.isFloat) {
            diags.error(Code.E0214, c.span, "cannot convert bool to " + target, "convert to an integer first");
            return target;
        }
        if (c.arg instanceof IntLit i && c.target.isInt() && !c.target.fits(i.value)) {
            diags.error(Code.E0202, c.arg.span, "literal " + i.value + " does not fit in " + target);
        }
        return target;
    }

    /**
     * `str[N](s)` and `list[T; N](xs)`: a str of any capacity, or a list of the same element type, with
     * capacity N. A longer value traps (R0004) when the program runs.
     */
    private Type resize(Resize r) {
        Type target = resolveType(r.targetRef);
        Type t = expr(r.arg, Type.isError(target) ? null : target);
        if (Type.isError(target) || Type.isError(t)) return target;
        if (target instanceof Type.Str) {
            // str[N](42), str[N](x), str[N](true): the text print writes for a number or bool.
            if (!(t instanceof Type.Str) && !Type.isNumeric(t) && !Type.isBool(t)) {
                diags.error(Code.E0214, r.span, "cannot convert " + t + " to " + target,
                    t instanceof Type.EnumT
                        ? "for the name of its variant, use variant_name: let name: " + target + " = variant_name("
                            + exprText(r.arg) + "); and parse_variant(name) reads it back"
                        : target + "(x) changes the capacity of a str, or makes the text of a number or bool; to turn another "
                            + "value into text, append it: var s: " + target + " = \"\"; append(mut s, " + exprText(r.arg) + "); "
                            + "or make its JSON: let s: " + target + " = to_json(" + exprText(r.arg) + ");");
            }
            return target;
        }
        Type elem = Type.elementOf(target);
        if (t instanceof Type.ListT l && l.elem().equals(elem)) return target;
        String hint;
        if (t instanceof Type.ArrayT a && a.elem().equals(elem)) {
            hint = "an array is not a list; slice(" + exprText(r.arg) + ", 0, "
                + (a.len() < 0 ? "len(" + exprText(r.arg) + ")" : String.valueOf(a.len())) + ") makes a list of its elements";
        } else if (t instanceof Type.ListT l) {
            hint = "the conversion changes only the capacity, and the elements are " + l.elem() + ", not " + elem
                + "; to convert each element, push them into a " + target + " in a loop";
        } else {
            hint = target + "(xs) changes the capacity of a list of " + elem;
        }
        diags.error(Code.E0214, r.span, "cannot convert " + t + " to " + target, hint);
        return target;
    }

    private Type unary(Unary u, Type expected) {
        return switch (u.op) {
            case NOT -> {
                Type t = expr(u.operand, Type.BOOL);
                if (!Type.isBool(t) && !Type.isError(t)) {
                    yield error(Code.E0211, u.operand.span, "`not` needs a bool, found " + t,
                        Type.isInt(t) ? "for bitwise complement use ~x" : null);
                }
                yield Type.BOOL;
            }
            case NEG -> {
                Type t = expr(u.operand, Type.isNumeric(expected) ? expected : null);
                if (Type.isError(t)) yield t;
                if (!Type.isNumeric(t) || !Type.kind(t).signed) {
                    yield error(Code.E0203, u.span, "unary `-` needs a signed integer or float, found " + t);
                }
                yield t;
            }
            default -> {
                Type t = expr(u.operand, Type.isInt(expected) ? expected : null);
                if (Type.isError(t)) yield t;
                if (!Type.isInt(t)) {
                    yield error(Code.E0203, u.span, "`~` needs an integer, found " + t,
                        Type.isBool(t) ? "for logical negation use `not`" : null);
                }
                yield t;
            }
        };
    }

    /** True for literals and operators on literals, whose type comes from context. */
    static boolean isUntyped(Expr e) {
        return switch (e) {
            case IntLit i -> true;
            case FloatLit f -> true;
            case Unary u -> u.op != UnOp.NOT && isUntyped(u.operand);
            case Binary b -> (b.op.isArith() || b.op.isBitwise() || b.op.isShift()) && isUntyped(b.left)
                && (b.op.isShift() || isUntyped(b.right));
            default -> false;
        };
    }

    /** An array literal, [a, b] or [v; n], which can also build a list of the type its context expects. */
    private static boolean isArrayLiteral(Expr e) {
        return e instanceof ArrayLit || e instanceof Repeat || e instanceof TupleLit;
    }

    /** True if an untyped expression contains a float literal, so that it must be a float. */
    static boolean hasFloatLiteral(Expr e) {
        return switch (e) {
            case FloatLit f -> true;
            case Unary u -> hasFloatLiteral(u.operand);
            case Binary b -> hasFloatLiteral(b.left) || hasFloatLiteral(b.right);
            default -> false;
        };
    }

    /**
     * Checks the two arguments of b, which take the same type: that type when {@code ok} holds for it, else Type.ERROR,
     * after E0201 unless an argument failed to check.
     */
    Type sameTwo(Call c, Builtin b, Type hint, java.util.function.Predicate<Type> ok, String what, String fix) {
        noMut(c.args.get(0), c.args.get(1));
        Type[] ts = sameTypeOperands(c.args.get(0).expr(), c.args.get(1).expr(), hint);
        if (Type.isError(ts[0]) || Type.isError(ts[1])) return Type.ERROR;
        if (ok.test(ts[0]) && ts[0].equals(ts[1])) return ts[0];
        return error(Code.E0201, c.span, b.name + "() needs two " + what + " of the same type, found " + ts[0] + " and " + ts[1], fix);
    }

    /**
     * Checks two operands that should share a type, typing literals from the other side. When both
     * sides are literals and nothing else gives the type, a float literal decides it, so that
     * {@code 2 + 1.5} types like {@code 1.5 + 2}. An array literal takes its type from the other side
     * too, so that {@code [1, 2] == xs} types like {@code xs == [1, 2]} when {@code xs} is a list.
     */
    Type[] sameTypeOperands(Expr l, Expr r, Type hint) {
        Type lt;
        Type rt;
        boolean rightFirst = isUntyped(l)
            && (!isUntyped(r) || hint == null && !hasFloatLiteral(l) && hasFloatLiteral(r))
            || isArrayLiteral(l) && !isArrayLiteral(r) && !isUntyped(r)
            // m == Option.None: the variant takes its type from m.
            || hint == null && contextTyped(l) && !contextTyped(r)
            // Option.None == Option.Some(2): the payload of the right side says what T is.
            || hint == null && givesNoType(l) && !givesNoType(r);
        if (rightFirst) {
            rt = expr(r, hint);
            lt = expr(l, Type.isError(rt) ? hint : rt);
        } else {
            lt = expr(l, hint);
            rt = expr(r, Type.isError(lt) ? hint : lt);
        }
        return new Type[] {lt, rt};
    }

    private Type binary(Binary b, Type expected) {
        BinOp op = b.op;
        if (op.isLogic()) {
            Type lt = expr(b.left, Type.BOOL);
            Type rt = expr(b.right, Type.BOOL);
            for (Object[] side : new Object[][] {{b.left, lt}, {b.right, rt}}) {
                Type t = (Type) side[1];
                if (!Type.isBool(t) && !Type.isError(t)) {
                    diags.error(Code.E0211, ((Expr) side[0]).span, "`" + op.text + "` needs bool operands, found " + t,
                        Type.isInt(t) ? "for bitwise operations use & or |; for conditions compare explicitly (x != 0)" : null);
                }
            }
            return Type.BOOL;
        }
        if (op.isShift()) {
            Type lt = expr(b.left, Type.isInt(expected) ? expected : null);
            Type rt = expr(b.right, null);
            if (Type.isError(lt) || Type.isError(rt)) return Type.ERROR;
            if (!Type.isInt(lt) || !Type.isInt(rt)) {
                return error(Code.E0203, b.span, "`" + op.text + "` needs integer operands, found " + lt + " and " + rt);
            }
            return lt;
        }
        Type hint = null;
        if (op.isArith() && Type.isNumeric(expected)) hint = expected;
        if (op.isBitwise() && Type.isInt(expected)) hint = expected;
        Type[] ts = sameTypeOperands(b.left, b.right, hint);
        Type lt = ts[0];
        Type rt = ts[1];
        if (Type.isError(lt) || Type.isError(rt)) return op.isArith() || op.isBitwise() ? Type.ERROR : Type.BOOL;
        if ((op.isEquality() || op.isOrdering()) && (Type.holdsSecret(lt) || Type.holdsSecret(rt))) {
            Expr secret = Type.holdsSecret(lt) ? b.left : b.right;
            diags.error(Code.E0801, b.span, "`" + op.text + "` would reveal something of the secret in `" + exprText(secret) + "` ("
                + secret.type + ")", op.isEquality() ? "compare two texts with secret_eq(a, b), in constant time, or the fields "
                    + "that are not secret one by one" : "secrets have no order; compare the fields that are not secret");
            return Type.BOOL;
        }
        if ((op.isEquality() || op.isOrdering()) && lt instanceof Type.Str && rt instanceof Type.Str) {
            // A failed assert prints the operands: a str as its bytes, which a slice read in place has.
            readInPlace(b.left);
            readInPlace(b.right);
        }
        if (op.isEquality()) {
            if (!Type.comparable(lt, rt)) {
                // `s[0] == "a"`: a byte, and a str of one ASCII character where its character literal was meant.
                StrLit one = Type.isInt(lt) && b.right instanceof StrLit r ? r : Type.isInt(rt) && b.left instanceof StrLit l ? l : null;
                if (one != null && one.value.length == 1 && one.value[0] >= 0) {
                    String text = exprText(one);
                    String body = text.length() >= 2 ? text.substring(1, text.length() - 1) : "";
                    String chr = body.equals("'") ? "'\\''" : "'" + body + "'";
                    diags.fixable(Code.E0201, b.span, "cannot compare " + lt + " with " + rt,
                        "a byte is compared with a character literal, in single quotes: " + chr,
                        text.startsWith("\"") && text.endsWith("\"") ? List.of(new Edit(one.span, chr)) : List.of());
                } else {
                    diags.error(Code.E0201, b.span, "cannot compare " + lt + " with " + rt,
                        Type.isNumeric(lt) && Type.isNumeric(rt) ? mixedHint(b, lt, rt) : null);
                }
            }
            return Type.BOOL;
        }
        if (op.isOrdering()) {
            if (lt instanceof Type.Str && rt instanceof Type.Str) {
                // Byte by byte, a prefix first: the order of sort, of C's strcmp and of `<` on str in Python or Rust.
                return Type.BOOL;
            }
            if (!Type.isNumeric(lt) || !Type.isNumeric(rt)) {
                // Two values of any other type are ordered as sort orders them: structs field by field, enums by
                // variant, tuples, arrays and lists element by element, and a type parameter as what it stands for.
                if (lt.equals(rt) && !Type.isNumeric(lt) && !(lt instanceof Type.Void) && !hasFunction(lt)) return Type.BOOL;
                String orderHint = lt instanceof Type.Str || rt instanceof Type.Str
                    ? "a str is ordered only against another str; " + (Type.isInt(lt) || Type.isInt(rt)
                        ? "compare one byte, s[i], with a character such as 'a'" : "turn the other side into text first")
                    : hasFunction(lt) || hasFunction(rt) ? "functions have no order; compare the other values in them"
                    : Type.comparable(lt, rt) ? "the two sides must have the same type, capacities included; widen the smaller: "
                        + (Type.assignable(lt, rt) ? rt + "(" + exprText(b.left) + ")" : lt + "(" + exprText(b.right) + ")")
                    : "values of different types have no order";
                diags.error(Code.E0203, b.span, "`" + op.text + "` needs two values of the same type, found " + lt + " and " + rt, orderHint);
            } else if (!lt.equals(rt)) {
                diags.error(Code.E0201, b.span, "cannot compare " + lt + " with " + rt, mixedHint(b, lt, rt));
            }
            return Type.BOOL;
        }
        boolean intOnly = op.isBitwise() || op == BinOp.MOD;
        if (!Type.isNumeric(lt) || !Type.isNumeric(rt) || intOnly && (!Type.isInt(lt) || !Type.isInt(rt))) {
            String need = intOnly ? "integers" : "numbers";
            String hint2 = null;
            if (op == BinOp.ADD && (lt instanceof Type.Str || rt instanceof Type.Str)) {
                hint2 = "strings are joined with append(mut s, a, b)";
            } else if (op == BinOp.ADD && (lt instanceof Type.ListT || rt instanceof Type.ListT)) {
                hint2 = "lists are joined with extend(mut xs, ys), and an element added with push(mut xs, x)";
            } else if (op == BinOp.MUL && (lt instanceof Type.Str && Type.isInt(rt) || rt instanceof Type.Str && Type.isInt(lt))) {
                hint2 = "repeat(s, n) is n copies of s: print(repeat(\"-\", 10)), or let line: str[64] = repeat(\"-\", 10);";
            } else if (op == BinOp.MOD && Type.isFloat(lt)) {
                hint2 = "% is only defined for integers";
            }
            return error(Code.E0203, b.span, "`" + op.text + "` needs " + need + ", found " + lt + " and " + rt, hint2);
        }
        if (!lt.equals(rt)) {
            // With a numeric target, convert the operands to it; "convert one side to the left's type" would
            // send `let avg: f64 = total / len(xs)` to an integer division and only then to f64. Narrowing a
            // float operand to an integer target would drop its fraction early, so that case keeps the old hint.
            String fix = Type.isNumeric(expected) && (Type.isFloat(expected) || Type.isInt(lt) && Type.isInt(rt))
                ? "convert the operands to " + expected + ": " + convertOperands(b, expected)
                : mixedHint(b, lt, rt);
            return error(Code.E0201, b.span, "operands of `" + op.text + "` have different types: " + lt + " and " + rt, fix);
        }
        return lt;
    }

    /**
     * The hint for the operands of {@code b}, numbers of the types {@code lt} and {@code rt}, where no type is expected
     * of the result: the side whose every value the other's type holds goes to that type (i32 to i64, f32 to f64), and
     * an integer to the float's type, which keep their values (i64(0.5) would drop the fraction, i32(n) trap);
     * otherwise the right side to the left's type.
     */
    private String mixedHint(Binary b, Type lt, Type rt) {
        if (Type.isFloat(lt) != Type.isFloat(rt)) {
            Type to = Type.isFloat(lt) ? lt : rt;
            return "convert the integer to " + to + ": " + convertOperands(b, to);
        }
        if (holdsAll(lt, rt) || holdsAll(rt, lt)) {
            Type to = holdsAll(lt, rt) ? lt : rt;
            return "convert to " + to + ", which holds every value of both: " + convertOperands(b, to);
        }
        return "convert one side explicitly, e.g. " + lt + "(" + exprText(b.right) + ")";
    }

    /** Whether the number type {@code to} holds every value of the number type {@code from}. */
    private static boolean holdsAll(Type to, Type from) {
        PrimKind t = Type.kind(to);
        PrimKind f = Type.kind(from);
        if (t == null || f == null) return false;
        if (t.isFloat || f.isFloat) return t.isFloat && f.isFloat && t.bits >= f.bits;
        return t.signed == f.signed ? t.bits >= f.bits : t.signed && t.bits > f.bits;
    }

    /** {@code b} with each operand not already of type {@code to} wrapped in a conversion to it. */
    private String convertOperands(Binary b, Type to) {
        return convertOperand(b.left, to) + " " + b.op.text + " " + convertOperand(b.right, to);
    }

    private String convertOperand(Expr e, Type to) {
        String text = exprText(e);
        if (e instanceof IntLit lit && !lit.isChar) return text; // a literal takes the type it is used as
        if (e instanceof Convert c && Type.isInt(e.type) && Type.isInt(c.arg.type) && !e.type.equals(to)) {
            return convertOperand(c.arg, to); // f64(len(xs)), not f64(i32(len(xs)))
        }
        if (!e.type.equals(to)) return to + "(" + text + ")";
        return e instanceof Binary ? "(" + text + ")" : text; // the span leaves out the source's parentheses
    }

    private Type arrayLit(ArrayLit a, Type expected) {
        if (unknownSize(a, expected, !a.elems.isEmpty())) {
            for (Expr e : a.elems) expr(e, Type.elementOf(expected));
            return Type.ERROR;
        }
        if (expected instanceof Type.ArrayT at) {
            if (a.elems.size() != at.len()) {
                diags.error(Code.E0201, a.span, "expected " + at.len() + " element(s) for " + at + ", found " + a.elems.size(),
                    a.elems.size() < at.len() ? "arrays always have exactly N elements; use list[T; N] for fewer" : null);
            }
            for (Expr e : a.elems) requireAssignable(e, expr(e, at.elem()), at.elem());
            return at;
        }
        if (expected instanceof Type.ListT lt) {
            if (lt.cap() >= 0 && a.elems.size() > lt.cap()) {
                diags.error(Code.E0201, a.span, "list literal has " + a.elems.size() + " elements but the capacity of "
                    + lt + " is " + lt.cap());
            }
            for (Expr e : a.elems) requireAssignable(e, expr(e, lt.elem()), lt.elem());
            return lt;
        }
        if (expected instanceof Type.DequeT dq) {
            if (dq.cap() >= 0 && a.elems.size() > dq.cap()) {
                diags.error(Code.E0201, a.span, "deque literal has " + a.elems.size() + " elements but the capacity of "
                    + dq + " is " + dq.cap());
            }
            for (Expr e : a.elems) requireAssignable(e, expr(e, dq.elem()), dq.elem());
            return dq;
        }
        if (expected instanceof Type.MapT mt) {
            // [(key, value), ...]: a key given twice keeps its last value.
            Type entry = new Type.TupleT(List.of(mt.key(), mt.value()));
            List<Expr> keys = new ArrayList<>();
            for (Expr e : a.elems) {
                Type et = expr(e, entry);
                if (!Type.assignable(et, entry) && !Type.isError(et)) {
                    diags.error(Code.E0201, e.span, "an entry of " + mt + " is a (key, value) pair " + entry + ", found " + et,
                        "write each entry as a pair: [(\"a\", 1), (\"b\", 2)]");
                }
                keys.add(e instanceof TupleLit t && t.elems.size() == 2 ? t.elems.get(0) : null);
            }
            int different = mt.cap() >= 0 && a.elems.size() > mt.cap() ? differentConstants(keys) : 0;
            if (different > mt.cap()) {
                diags.error(Code.E0201, a.span, "map literal has " + different + " different keys but the capacity of " + mt
                    + " is " + mt.cap(), "a key given twice is kept once; make the capacity at least " + different);
            }
            return mt;
        }
        if (expected instanceof Type.SetT st) {
            for (Expr e : a.elems) requireAssignable(e, expr(e, st.elem()), st.elem());
            // A value given twice is kept once.
            int different = st.cap() >= 0 && a.elems.size() > st.cap() ? differentConstants(a.elems) : 0;
            if (different > st.cap()) {
                diags.error(Code.E0201, a.span, "set literal has " + different + " different values but the capacity of " + st
                    + " is " + st.cap(), "a value given twice is kept once; make the capacity at least " + different);
            }
            return st;
        }
        if (a.elems.isEmpty()) {
            if (expected != null && Type.isError(expected)) return Type.ERROR;
            return error(Code.E0216, a.span, "cannot infer the type of an empty list literal",
                "assign it to a typed variable: let xs: list[i32; 8] = [];");
        }
        // The element type comes from the first element that is not a bare literal (or, among
        // literals only, from a float literal), so that [1, x] types like [x, 1] and [1, 2.5] like
        // [2.5, 1]. Strings and lists then widen to the largest capacity: ["a", "bbb"] is a [str[3]; 2].
        int n = a.elems.size();
        int anchor = 0;
        for (int i = 0; i < n; i++) {
            if (!isUntyped(a.elems.get(i))) {
                anchor = i;
                break;
            }
            if (hasFloatLiteral(a.elems.get(i)) && !hasFloatLiteral(a.elems.get(anchor))) anchor = i;
        }
        Type[] ts = new Type[n];
        ts[anchor] = expr(a.elems.get(anchor), null);
        Type t0 = ts[anchor];
        if (t0 instanceof Type.Void) {
            diags.error(Code.E0201, a.elems.get(anchor).span, "`" + exprText(a.elems.get(anchor)) + "` returns nothing, "
                + "so it cannot be an element of an array", "call it as a statement of its own");
            for (int i = 0; i < n; i++) if (i != anchor) expr(a.elems.get(i), null);
            return Type.ERROR;
        }
        Type elem = t0;
        for (int i = 0; i < n; i++) {
            if (i != anchor) ts[i] = expr(a.elems.get(i), Type.isError(t0) ? null : t0);
            elem = widen(elem, ts[i]);
        }
        for (int i = 0; i < n; i++) requireAssignable(a.elems.get(i), ts[i], elem);
        return Type.isError(elem) ? elem : new Type.ArrayT(elem, n);
    }

    /** The smaller of two str (or list) types widened to the larger capacity; otherwise {@code a}. */
    static Type widen(Type a, Type b) {
        if (a instanceof Type.Str x && b instanceof Type.Str y) return y.cap() > x.cap() ? y : x;
        if (a instanceof Type.ListT x && b instanceof Type.ListT y && x.elem().equals(y.elem())) return y.cap() > x.cap() ? y : x;
        return a;
    }

    /**
     * Reports a literal that should fill a list or array whose capacity or length is a parameter's `_`, unknown
     * here; only an empty list literal is sure to fit. Returns whether it did.
     */
    private boolean unknownSize(Expr lit, Type expected, boolean elements) {
        if ((expected instanceof Type.MapT mt && mt.cap() < 0 || expected instanceof Type.SetT st && st.cap() < 0) && elements) {
            diags.error(Code.E0201, lit.span, "a literal may not fit " + expected + ": its capacity is not known here",
                "clear it and insert each entry, which traps (R0004) when it is full: clear(mut m); insert(mut m, k, v);");
            return true;
        }
        if (expected instanceof Type.DequeT dq && dq.cap() < 0 && elements) {
            diags.error(Code.E0201, lit.span, "a deque literal may not fit " + expected + ": its capacity is not known here",
                "clear the deque and push each element, which traps (R0004) when it is full: clear(mut q); push(mut q, v);");
            return true;
        }
        if (expected instanceof Type.ListT lt && lt.cap() < 0 && elements) {
            diags.error(Code.E0201, lit.span, "a list literal may not fit " + expected + ": its capacity is not known here",
                "clear the list and push each element, which traps (R0004) when it is full: clear(mut xs); push(mut xs, v);");
            return true;
        }
        if (expected instanceof Type.ArrayT at && at.len() < 0) {
            diags.error(Code.E0201, lit.span, "an array literal may not have the length of " + expected
                    + ": it is not known here", "set the elements one at a time: for i in 0..len(xs) { xs[i] = v; }");
            return true;
        }
        return false;
    }

    /**
     * `if c then a else b`: the branches share a type, as the operands of `+` do, and a str or list branch widens
     * to the larger capacity. What split, join and the like build takes the type the whole expression is stored as.
     */
    private Type ifExpr(IfExpr i, Type expected) {
        statements.condition(i.cond, "if");
        Expr outer = ctx.stored;
        Type[] ts;
        if (outer == i && (typedByTarget(i.then) || typedByTarget(i.otherwise))) {
            ctx.stored = i.then;
            Type a = expr(i.then, expected);
            ctx.stored = i.otherwise;
            Type b = expr(i.otherwise, expected);
            ts = new Type[] {a, b};
        } else {
            ts = sameTypeOperands(i.then, i.otherwise, expected);
        }
        ctx.stored = outer;
        Type a = ts[0];
        Type b = ts[1];
        if (Type.isError(a) || Type.isError(b)) return Type.ERROR;
        if (a instanceof Type.Void || b instanceof Type.Void) {
            return error(Code.E0201, (a instanceof Type.Void ? i.then : i.otherwise).span,
                "a branch of an if expression returns nothing", "use an if statement: if c { f(); } else { g(); }");
        }
        Type t = widen(a, b);
        if (!Type.assignable(a, t) || !Type.assignable(b, t)) {
            String hint;
            if (Type.isNumeric(a) && Type.isNumeric(b)) {
                hint = "convert one: if c then " + exprText(i.then) + " else " + a + "(" + exprText(i.otherwise) + ")";
            } else if (Type.hasAnyCapacity(a) || Type.hasAnyCapacity(b)) {
                String to = (a instanceof Type.Str ? "str[64]" : a.toString().replaceAll("_]$", "16]"));
                hint = "their `_` capacities are not known to be the same; convert both to one: if c then " + to + "("
                    + exprText(i.then) + ") else " + to + "(" + exprText(i.otherwise) + ")";
            } else {
                hint = "give both branches the same type";
            }
            return error(Code.E0201, i.span, "the branches of an if expression have different types: " + a + " and " + b, hint);
        }
        return t;
    }

    /** Whether {@code e} is a call of split, words, chars, join, replace or a formatter, which takes its type from where it is stored. */
    static boolean typedByTarget(Expr e) {
        return e instanceof Call c && Builtin.byName(c.name) != null && Builtin.byName(c.name).typedByTarget();
    }

    /** `xs[from..to]`: the type of slice(xs, from, to), a list for an array. */
    private Type sliceExpr(SliceExpr s) {
        Type t = expr(s.target, null);
        for (Expr e : new Expr[] {s.from, s.to}) {
            if (e == null) continue;
            Type it = expr(e, Type.I64);
            if (!Type.isInt(it) && !Type.isError(it)) diags.error(Code.E0212, e.span, "a slice's bounds are integers, found " + it);
            else if (wide(it)) notWide(e.span, "a slice's bound", it);
        }
        if (Type.isError(t)) return t;
        if (t instanceof Type.ArrayT a) return a.len() < 0 ? new Type.ListT(a.elem(), a.len()) : new Type.ListT(a.elem(), a.len());
        if (t instanceof Type.Str || t instanceof Type.ListT) return t;
        return error(Code.E0212, s.target.span, "cannot slice a value of type " + t, "a slice is part of a str, list or array: xs[1..3]");
    }

    /**
     * Marks {@code e}, if it is a slice, as read where it is: its reader takes only its elements and length, at once,
     * so the C backend need not copy it.
     */
    static void readInPlace(Expr e) {
        if (e instanceof SliceExpr s) s.view = true;
    }

    /** `(a, b, ...)`: with an expected tuple type of as many elements, each element is checked against its type. */
    private Type tupleLit(TupleLit t, Type expected) {
        if (expected instanceof Type.TupleT et && et.elems().size() == t.elems.size()) {
            for (int i = 0; i < t.elems.size(); i++) {
                Expr e = t.elems.get(i);
                Type want = et.elems().get(i);
                requireAssignable(e, expr(e, want), want);
            }
            return expected;
        }
        List<Type> ts = new ArrayList<>();
        boolean bad = false;
        for (Expr e : t.elems) {
            Type x = expr(e, null);
            if (x instanceof Type.Void) {
                diags.error(Code.E0201, e.span, "`" + exprText(e) + "` returns nothing, so it cannot be an element of a tuple",
                    "call it as a statement of its own");
                bad = true;
            }
            bad |= Type.isError(x);
            ts.add(x);
        }
        return bad ? Type.ERROR : new Type.TupleT(ts);
    }

    private Type repeat(Repeat r, Type expected) {
        if (unknownSize(r, expected, true)) {
            constSize(r.count, "repeat count");
            expr(r.value, Type.elementOf(expected));
            return Type.ERROR;
        }
        int n = constSize(r.count, "repeat count");
        r.n = Math.max(n, 0);
        if (expected instanceof Type.DequeT) {
            expr(r.value, null);
            return error(Code.E0201, r.span, "[v; n] cannot fill a deque", "start empty, [], and push each value");
        }
        if (expected instanceof Type.MapT || expected instanceof Type.SetT) {
            expr(r.value, null);
            return error(Code.E0201, r.span, "[v; n] repeats one value, which a " + (expected instanceof Type.MapT ? "map" : "set")
                + " holds once", "write the entries, or start empty: []");
        }
        if (expected instanceof Type.ArrayT at) {
            if (n >= 0 && n != at.len()) {
                diags.error(Code.E0201, r.span, "expected " + at.len() + " elements for " + at + ", found [_; " + n + "]");
            }
            requireAssignable(r.value, expr(r.value, at.elem()), at.elem());
            return at;
        }
        if (expected instanceof Type.ListT lt) {
            if (n > lt.cap()) diags.error(Code.E0201, r.span, "[_; " + n + "] exceeds the capacity of " + lt);
            requireAssignable(r.value, expr(r.value, lt.elem()), lt.elem());
            return lt;
        }
        Type t = expr(r.value, null);
        if (t instanceof Type.Void) {
            return error(Code.E0201, r.value.span, "`" + exprText(r.value) + "` returns nothing, "
                + "so it cannot be an element of an array", "call it as a statement of its own");
        }
        return n < 0 || Type.isError(t) ? Type.ERROR : new Type.ArrayT(t, n);
    }

    // =================================================================== helpers

    void requireAssignable(Expr e, Type from, Type to) {
        if (Type.assignable(from, to)) return;
        mismatch(e, from, to);
    }

    void mismatch(Expr e, Type from, Type to) {
        String hint = null;
        String charFix = null;
        if (e instanceof StrLit s && s.value.length == 1 && Type.isInt(to)) {
            // `let c: u8 = "a";`: a one-byte string where a character is wanted.
            int b = s.value[0] & 0xFF;
            String ch = b >= 0x20 && b < 0x7F && b != '\'' && b != '\\' ? "'" + (char) b + "'" : null;
            String lit = ch != null ? ch : "'a'";
            hint = "a character is written in single quotes, " + lit + ", and is a u8"
                + (to.equals(Type.U8) ? "" : "; convert it: " + to + "(" + lit + ")");
            if (ch != null) charFix = to.equals(Type.U8) ? ch : to + "(" + ch + ")";
        } else if (Type.isInt(from) && Type.isFloat(to) && e instanceof Binary b && b.op == BinOp.DIV) {
            hint = "convert the operands to divide as floats: " + convertOperands(b, to) + "; "
                + to + "(" + exprText(e) + ") would divide integers first and drop the fraction";
        } else if (Type.isNumeric(from) && Type.isNumeric(to)) {
            hint = "convert explicitly: " + to + "(" + exprText(e) + ")";
        } else if (Type.isNumeric(from) && Type.isBool(to)) {
            hint = "there is no truthiness; compare explicitly, e.g. " + exprText(e) + " != 0";
        } else if (Type.isBool(from) && Type.isInt(to)) {
            hint = "convert explicitly: " + to + "(" + exprText(e) + ")";
        } else if (from instanceof Type.Str && to instanceof Type.Str ts && ts.cap() < 0) {
            hint = "the capacity of " + to + " is not known here, so only an empty str is sure to fit; append the text to "
                + "an empty one instead, which traps (R0004) if it does not fit";
        } else if (from instanceof Type.ListT fl && to instanceof Type.ListT tl && tl.cap() < 0 && fl.elem().equals(tl.elem())) {
            hint = "the capacity of " + to + " is not known here, so only an empty list is sure to fit; push the elements "
                + "to an empty one instead, which traps (R0004) when it is full";
        } else if (from instanceof Type.Str && to instanceof Type.Str && e instanceof StrLit) {
            hint = "a " + from + " may not fit in " + to + "; increase the capacity of the target";
        } else if (from instanceof Type.Str && to instanceof Type.Str ts) {
            hint = "a " + from + " may not fit in " + to + "; convert it: " + to + "(" + exprText(e)
                + "), which traps (R0004) if it is longer than " + ts.cap() + " bytes"
                + (e.isPlace() ? " (check len(" + exprText(e) + ") first)" : "") + ", or increase the capacity of the target";
        } else if (from instanceof Type.ListT fl && to instanceof Type.ListT tl && fl.elem().equals(tl.elem())) {
            hint = "a " + from + " may not fit in " + to + "; convert it: " + to + "(" + exprText(e)
                + "), which traps (R0004) if it has more than " + tl.cap() + " elements, or increase the capacity of the target";
        } else if (from instanceof Type.ListT && to instanceof Type.ListT) {
            hint = "lists convert only to lists of the same element type";
        } else if (from instanceof Type.ArrayT && to instanceof Type.ListT) {
            hint = "arrays and lists are different types; only array literals like [1, 2] can initialize a list";
        } else if (capacityOnly(from, to) instanceof Type[] pair) {
            hint = nestedCapacityHint(e, from, pair[0], pair[1]);
        }
        List<Edit> fix = List.of();
        String text = Type.isNumeric(from) && Type.isNumeric(to) && lossless(Type.kind(from), Type.kind(to)) ? wholeText(e) : null;
        if (text != null) fix = List.of(new Edit(e.span, to + "(" + text + ")"));
        if (charFix != null) fix = List.of(new Edit(e.span, charFix));
        diags.fixable(Code.E0201, e.span, "type mismatch: expected " + to + ", found " + from, hint, fix);
    }

    /**
     * The hint for two types that differ only in the capacity of a str, list, map or set inside them, as
     * Option<(str[65536], str[65536])> and Option<(str[256], str[256])>: {@code inner} is the first such part of
     * {@code from}, {@code want} that of the target. When the value is a call with an argument of that part's
     * capacity, as split_once(line, ',') with a long line, it names the argument to narrow.
     */
    private String nestedCapacityHint(Expr e, Type from, Type inner, Type want) {
        String declare = "or declare the target as " + from;
        // The part may be smaller than the one wanted, as url_host(s) of a str[32] stored as an Option<str[64]>:
        // then the value it is made from is widened, which a plain assignment does and nothing traps.
        boolean widen = Type.capacity(inner) < Type.capacity(want);
        if (e instanceof Call c) {
            for (Arg a : c.args) {
                if (!a.mut() && a.expr() instanceof Name n && n.local != null && sameKind(n.local.type, inner)
                        && Type.capacity(n.local.type) == Type.capacity(inner)) {
                    Type resized = n.local.type instanceof Type.Str ? new Type.Str(Type.capacity(want)) : withCapacity(n.local.type, Type.capacity(want));
                    String held = "`" + n.name + "` is a " + n.local.type + ", so the result holds a " + inner + " where " + want + " is wanted; ";
                    if (widen) {
                        return held + "widen it first, let " + n.name + "_wide: " + resized + " = " + n.name + ";, and pass that, " + declare;
                    }
                    String unit = inner instanceof Type.Str ? "longer than " + Type.capacity(want) + " bytes"
                        : "has more than " + Type.capacity(want) + " elements";
                    return held + "narrow it first, let " + n.name + "_short: " + resized + " = " + resized + "(" + n.name
                        + ");, and pass that (it traps (R0004) if `" + n.name + "` is " + unit + ", so check len(" + n.name
                        + ") first), " + declare;
                }
            }
        }
        return "the two differ only in capacity: " + from + " holds a " + inner + " where " + want + " is wanted; "
            + (widen ? "widen" : "narrow") + " the value it is made from first, " + declare;
    }

    private static boolean sameKind(Type a, Type b) {
        return a instanceof Type.Str && b instanceof Type.Str
            || a instanceof Type.ListT la && b instanceof Type.ListT lb && la.elem().equals(lb.elem());
    }

    private static Type withCapacity(Type t, int cap) {
        return t instanceof Type.ListT l ? new Type.ListT(l.elem(), cap) : t;
    }

    /**
     * When {@code from} and {@code to} differ only in the capacity of strs, lists, maps or sets somewhere inside
     * an Option, Result, tuple or other type with type arguments, the first such pair: {from part, to part}.
     * Null when they differ in anything else, or at the top level (which {@link #mismatch} explains on its own).
     */
    private static Type[] capacityOnly(Type from, Type to) {
        if (from instanceof Type.Str || from instanceof Type.ListT || from instanceof Type.MapT || from instanceof Type.SetT) return null;
        Type[] found = nestedCapacity(from, to);
        return found != null && found.length == 2 ? found : null;
    }

    /** {} when equal, {from part, to part} for the first differing capacity, null when they differ otherwise. */
    private static Type[] nestedCapacity(Type from, Type to) {
        if (from.equals(to)) return new Type[0];
        List<Type> fs;
        List<Type> ts;
        switch (from) {
            case Type.Str a when to instanceof Type.Str b -> {
                return a.cap() >= 0 && b.cap() >= 0 ? new Type[] {a, b} : null;
            }
            case Type.ListT _, Type.SetT _, Type.MapT _ when to.getClass() == from.getClass() -> {
                int a = Type.capacity(from);
                int b = Type.capacity(to);
                fs = Type.elems(from);
                ts = Type.elems(to);
                if (a != b) return fs.equals(ts) && a >= 0 && b >= 0 ? new Type[] {from, to} : null;
            }
            case Type.ArrayT a when to instanceof Type.ArrayT b && a.len() == b.len() -> {
                fs = List.of(a.elem());
                ts = List.of(b.elem());
            }
            case Type.TupleT a when to instanceof Type.TupleT b -> {
                fs = a.elems();
                ts = b.elems();
            }
            case Type.StructT a when to instanceof Type.StructT b && Ast.origin(a.decl()) == Ast.origin(b.decl()) -> {
                fs = Type.typeArgs(a);
                ts = Type.typeArgs(b);
            }
            case Type.EnumT a when to instanceof Type.EnumT b && Ast.origin(a.decl()) == Ast.origin(b.decl()) -> {
                fs = Type.typeArgs(a);
                ts = Type.typeArgs(b);
            }
            default -> {
                return null;
            }
        }
        if (fs.isEmpty() || fs.size() != ts.size()) return null;
        Type[] first = null;
        for (int i = 0; i < fs.size(); i++) {
            Type[] r = nestedCapacity(fs.get(i), ts.get(i));
            if (r == null) return null;
            if (first == null && r.length == 2) first = r;
        }
        return first == null ? new Type[0] : first;
    }

    /** Whether every value of {@code from} converts to {@code to} exactly: a wider integer, or a float with enough bits. */
    private static boolean lossless(PrimKind from, PrimKind to) {
        if (from.isInt() && to.isInt()) return to.min().compareTo(from.min()) <= 0 && to.max().compareTo(from.max()) >= 0;
        if (from.isInt() && to.isFloat) return from.bits <= (to == PrimKind.F32 ? 16 : 32);
        return from == PrimKind.F32 && to == PrimKind.F64;
    }

    /**
     * The source text of {@code e} when its span is sure to cover all of it, so that a fix can wrap it: a name, a field
     * or index of one, or a call, each on one line. Null for anything else.
     */
    private String wholeText(Expr e) {
        String text = exprText(e);
        return switch (e) {
            case Name n -> text.equals(n.name) ? text : null;
            case FieldAccess f -> {
                String target = wholeText(f.target);
                yield target != null && text.equals(target + "." + f.name) ? text : null;
            }
            case Index ix -> {
                String target = wholeText(ix.target);
                yield target != null && text.startsWith(target + "[") && text.endsWith("]") && balanced(text) ? text : null;
            }
            case Call c -> text.startsWith(c.name + "(") && text.endsWith(")") && balanced(text) ? text : null;
            default -> null;
        };
    }

    /** Whether the brackets of {@code text} pair up, outside string and character literals. */
    private static boolean balanced(String text) {
        int depth = 0;
        char quote = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (quote != 0) {
                if (ch == '\\') i++;
                else if (ch == quote) quote = 0;
                continue;
            }
            if (ch == '"' || ch == '\'') quote = ch;
            else if (ch == '(' || ch == '[') depth++;
            else if ((ch == ')' || ch == ']') && --depth < 0) return false;
        }
        return depth == 0 && quote == 0;
    }

    /** The builtin that a function of another language with the same arguments is, or null. */
    private static String renamedBuiltin(String name) {
        return switch (name) {
            case "println", "printLn", "puts", "console_log", "echo" -> "print";
            case "length", "size", "strlen" -> "len";
            case "capacity" -> "cap";
            default -> null;
        };
    }

    /** E0102 for `receiver.method(...)`, with the call it means as the hint and the fix. */
    private void noMethods(VariantCall v, String receiver, Type receiverType) {
        diags.fixable(Code.E0102, v.span, "there are no methods: `" + receiver + "." + v.variantName + "(...)` is not valid",
            methodHint(receiver, v.variantName, v.args.size(), receiverType), methodFix(v, receiver, receiverType));
    }

    /**
     * The hint for `receiver.name(...)` with {@code args} arguments: the call of the function it means, with the value
     * as the first argument, or, where no function has that name, the one to use instead.
     */
    String methodHint(String receiver, String name, int args, Type receiverType) {
        String fn = methodFunction(name, args, receiverType);
        if (Builtin.byName(fn) == null && !fns.containsKey(fn)) {
            // `n.Circle(1.0)`: a variant of an enum, with a variable's name where the enum's goes.
            if (variantOwner(name) != null) {
                return "an enum variant is written with its enum's name: " + variantOwner(name).name + "." + name + "(...)";
            }
            String instead = FunctionHints.forName(name);
            return "there is no function `" + name + "` either; " + (instead != null ? instead
                : "a function takes the value as its first argument, as len(xs) and push(mut xs, x) do");
        }
        return "pass the value as the first argument: " + fn + "(" + (modifiesFirstArgument(fn) ? "mut " : "") + receiver
            + (args == 0 ? "" : ", ...") + ")";
    }

    /**
     * The function a method of another language is, with the same arguments after the value and the same result: its
     * own name, or the builtin it stands for (xs.length() is len(xs), s.toUpperCase() is to_upper(s)).
     */
    private static String methodFunction(String name, int args, Type receiverType) {
        if (args == 0 && (name.equals("length") || name.equals("size"))) return "len";
        if (args == 0 && name.equals("capacity")) return "cap";
        if (receiverType instanceof Type.ListT && args == 1 && switch (name) {
            case "append", "push_back", "add" -> true;
            default -> false;
        }) {
            return "push";
        }
        return switch (name) {
            case "indexOf" -> "index_of";
            case "lastIndexOf" -> "last_index_of";
            case "includes" -> "contains";
            case "startsWith", "startswith" -> "starts_with";
            case "endsWith", "endswith" -> "ends_with";
            case "toUpperCase", "upper" -> "to_upper";
            case "toLowerCase", "lower" -> "to_lower";
            case "strip" -> "trim";
            case "lstrip", "trimStart", "trimLeft" -> "trim_start";
            case "rstrip", "trimEnd", "trimRight" -> "trim_end";
            default -> name;
        };
    }

    /**
     * `xs.push(1)`, which has no methods to call, as the call it means: push(mut xs, 1). The method's name stays, or
     * becomes the builtin another language's name stands for (xs.length() is len(xs)); only a function that exists.
     */
    private List<Edit> methodFix(VariantCall v, String receiver, Type receiverType) {
        String text = exprText(v);
        if (!text.startsWith(receiver + ".") || !text.endsWith(")") || !balanced(text)) return List.of();
        String name = methodFunction(v.variantName, v.args.size(), receiverType);
        if (Builtin.byName(name) == null && !fns.containsKey(name)) return List.of();
        StringBuilder sb = new StringBuilder(name).append('(');
        if (modifiesFirstArgument(name)) sb.append("mut ");
        sb.append(receiver);
        for (Arg a : v.args) {
            String arg = exprText(a.expr());
            if (a.span().line() != v.span.line()) return List.of();
            sb.append(", ").append(a.mut() ? "mut " : "").append(arg);
        }
        return List.of(new Edit(v.span, sb.append(')').toString()));
    }

    String exprText(Expr e) {
        String t = (e.span.file() == null ? diags.source() : e.span.file()).text(e.span);
        return t.isEmpty() ? "x" : t;
    }

    /** Can this expression be evaluated at compile time? */
    static boolean isConst(Expr e) {
        return isConst(e, false);
    }

    /**
     * Whether {@code e} is a constant expression; with {@code calls}, one that a constant computed by the program's
     * functions may have, whose calls of them (with constant arguments) and uses of other such constants count too.
     */
    static boolean isConst(Expr e, boolean calls) {
        return isConst(e, calls, null);
    }

    /**
     * The builtins that are not constants but compute their value from their arguments alone: those that call a function
     * they are given, and assert_eq. SureTraps runs them as it runs calls of the program's functions.
     */
    static final Set<Builtin> COMPUTING = EnumSet.of(Builtin.ANY, Builtin.ALL, Builtin.COUNT_IF, Builtin.FIND_INDEX,
        Builtin.MIN_BY, Builtin.MAX_BY, Builtin.FOLD, Builtin.TRANSFORM, Builtin.ASSERT_EQ);

    /**
     * Whether {@code e} has a value known before the run: {@link #isConst(Expr, boolean)}, where a variable also counts
     * when {@code known} says its value is, and a {@link #COMPUTING} builtin with known arguments too (SureTraps evaluates
     * such expressions in a frame that holds those values). With {@code known} null, as for a constant: neither.
     */
    static boolean isConst(Expr e, boolean calls, java.util.function.Predicate<LocalVar> known) {
        return switch (e) {
            case Name n when n.local != null -> n.function == null && n.capacity == null && !n.local.byRef && known != null
                && known.test(n.local);
            case Name n -> n.capacity != null || n.function != null || n.constant != null && (n.constant.value != null
                || calls && n.constant.computed);
            case FieldAccess f -> f.function != null || (f.constant != null ? f.constant.value != null || calls && f.constant.computed
                : f.variant != null || isConst(f.target, calls, known));
            case Index i -> isConst(i.target, calls, known) && isConst(i.index, calls, known);
            case Call c when c.asExpr != null -> isConst(c.asExpr, calls, known);
            case Call c -> (c.builtin != null && (c.builtin.pure || known != null && COMPUTING.contains(c.builtin))
                    || calls && c.fn != null && !c.fn.host)
                && c.args.stream().allMatch(a -> !a.mut() && isConst(a.expr(), calls, known));
            case VariantCall v -> v.asCall != null ? isConst(v.asCall, calls, known) : v.args.stream().allMatch(a -> isConst(a.expr(), calls, known));
            case Repeat r -> isConst(r.value, calls, known);
            // Its arms bind names, which need a frame.
            case MatchExpr m -> false;
            // It returns from a function.
            case Try t -> false;
            // It runs statements, in a frame.
            case LoopExpr l -> false;
            case CallValue c -> false;
            // A closure that reads no variable is a function.
            case Lambda l -> l.fn.captures.isEmpty() && l.fn.boundCaptures.isEmpty();
            default -> e.parts().stream().allMatch(x -> isConst(x, calls, known));
        };
    }

    /**
     * How many different values the constant numbers, bools and strs among {@code keys} have, any other key (or null)
     * counting for none: the fewest keys a set or map literal of them holds, since the others may repeat these. Values
     * differ as a set orders them: -0.0 and 0.0 differ, two NaNs do not, and a str is its bytes.
     */
    private int differentConstants(List<Expr> keys) {
        Set<Object> seen = new HashSet<>();
        // Evaluated now, in this process, like a constant, so what they build fits the memory budget together: a literal
        // of many large strs must not exhaust the memory of the checker. Past the budget the rest count for none.
        long built = 0;
        for (Expr k : keys) {
            if (k == null || Type.isError(k.type) || !(k.type instanceof Type.Prim || k.type instanceof Type.Str) || !isConst(k)) continue;
            built = Layout.add(built, Layout.add(Layout.size(k.type), Temporaries.expr(k)));
            if (maxStack > 0 && built > maxStack) break;
            Object v;
            try {
                v = Interpreter.evalConst(k);
            } catch (Trap t) {
                // The program stops there when it runs, before the literal is full.
                continue;
            }
            // A Double equals another as sort compares them, which Double.equals does.
            seen.add(v instanceof Values.StrV s ? new String(s.b, 0, s.len, StandardCharsets.ISO_8859_1) : v);
        }
        return seen.size();
    }

    static String didYouMean(String name, Collection<String> candidates) {
        String best = Spelling.closest(name, candidates, name.length());
        return best == null ? null : "did you mean `" + best + "`?";
    }
}
