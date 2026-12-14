package alang.check;

import alang.ast.*;
import alang.ast.Ast.*;
import alang.diag.*;
import alang.interp.*;
import alang.types.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * The checks of functions as wholes: their signatures and bodies, generic instances and their bounds, interfaces
 * and impls, function values, host fns (their `uses`, `limit` and `untrusted` clauses) and the ban on recursion.
 * Part of the {@link Checker}, which calls {@link #signature} for every function and {@link #body} to check one, and
 * which this calls back for types, statements, expressions and diagnostics.
 */
final class Functions {
    private final Checker ck;

    Functions(Checker ck) {
        this.ck = ck;
    }

    /** Resolves parameter and return types; may run lazily (e.g. from a constant initializer). */
    void signature(FnDecl f) {
        if (!ck.signed.add(f)) return;
        Checker.Ctx saved = ck.ctx;
        splitCapacityParams(f);
        enterFn(f);
        if (f.origin == null) checkTypeParams(f);
        bounds(f);
        Set<String> names = new HashSet<>();
        int[] savedCapacities = ck.paramCapacities;
        ck.paramCapacities = new int[1];
        for (Param p : f.params) {
            Type t = ck.resolveType(p.typeRef());
            if (p.mut() && p.typeRef() instanceof FnRef) {
                ck.diags.error(Code.E0217, p.span(), "a parameter of a function type cannot be `mut`", "remove `mut`");
                t = Type.ERROR;
            }
            if ((f.tool || f.name.equals("main")) && (Checker.hasFunction(t) || Type.hasTypeVar(t))) {
                ck.diags.error(f.tool ? Code.E0601 : Code.E0602, p.typeRef().span(), (f.tool ? "a tool's" : "`main`'s")
                    + " parameters have fixed types: no type parameters or functions",
                    "callers send JSON values; have the tool call a generic function of your own");
                t = Type.ERROR;
            }
            // An instance's parameters have the capacities of the call that made it in place of their `_`s. One the
            // function as written got wrong, such as a tool's `_` (E0217, reported for it), gives the call no capacity
            // to put there: it stays wrong.
            if (f.origin != null) {
                Type written = f.origin.paramVars.get(f.paramVars.size()).type;
                t = Type.isError(written) ? Type.ERROR : Type.substitute(t, f.capacities);
            }
            if (Type.hasAnyCapacity(t) && (f.tool || f.name.equals("main"))) {
                ck.diags.error(Code.E0217, p.typeRef().span(), (f.tool ? "a tool's parameters need" : "the input of `main` needs")
                        + " a constant capacity, not `_`",
                    f.tool ? "the tool's JSON schema states it (maxLength, maxItems); write the most it accepts, e.g. "
                        + p.name() + ": " + t.toString().replace("_", t instanceof Type.Str ? "256" : "16")
                        : "write the most bytes of input the program accepts: " + p.name() + ": str[4096]");
                t = Type.ERROR;
            }
            if (!names.add(p.name())) {
                ck.diags.error(Code.E0105, p.span(), "duplicate parameter `" + p.name() + "`");
            } else {
                ck.checkNameFree(p.name(), p.span());
            }
            if (p.name().equals("result") && !f.ensures.isEmpty()) {
                ck.diags.error(Code.E0105, p.span(), "parameter `result` conflicts with `result` in ensures",
                    "rename the parameter");
            }
            LocalVar v = new LocalVar(p.name(), p.span(), t, p.mut(), p.mut(), f.locals.size());
            f.locals.add(v);
            f.paramVars.add(v);
            if (f.tool && p.mut()) {
                ck.diags.error(Code.E0601, p.span(), "tool functions cannot take `mut` parameters",
                    "tools receive JSON arguments; return the new value instead");
            }
            if (f.host) hostParam(p, t);
            if (p.untrusted() && !f.host) {
                ck.diags.error(Code.E0603, p.untrustedSpan(), "only a host fn's parameter can be marked `untrusted`",
                    "remove `untrusted`: what an ordinary function does with outside data the checker follows itself; mark the "
                        + "parameter of the host fn it reaches that takes such data, as in host fn send(body: untrusted str[1024])");
            }
        }
        ck.paramCapacities = savedCapacities;
        // After the parameters, which give each capacity parameter its `_`: the result may have them too.
        f.ret = f.retRef == null ? Type.VOID : ck.resolveType(f.retRef);
        if (f.tool && Checker.hasFunction(f.ret)) {
            ck.diags.error(Code.E0601, f.retRef.span(), "a tool's result is sent as JSON, which holds no functions",
                "return the data the caller needs, such as the function's name as a str");
            f.ret = Type.ERROR;
        }
        if (f.tool && Type.holdsSecret(f.ret)) {
            ck.diags.error(Code.E0801, f.retRef.span(), "a tool's result goes back to its caller, so it cannot hold a secret: "
                + f.ret + " does", "return what the caller needs to know without the secret, such as whether it matched: "
                    + "secret_eq(a, b), or a signature made with it: hmac_sha256(key, data)");
            f.ret = Type.ERROR;
        }
        if (f.host && (Checker.hasFunction(f.ret) || Type.hasAnyCapacity(f.ret))) {
            ck.diags.error(Code.E0603, f.retRef.span(), "a host fn's result comes back as JSON, of a type with fixed capacities and no "
                + "functions", "return the data itself, with the most it may hold, e.g. str[256] or list[i64; 64]");
            f.ret = Type.ERROR;
        }
        if (f.host && f.name.equals("main")) {
            ck.diags.error(Code.E0603, f.nameSpan, "`main` cannot be a host fn", "write fn main() { ... } with a body");
        }
        if (f.origin != null) f.ret = Type.substitute(f.ret, f.capacities);
        for (int i = 0; i < f.capacityParams.size(); i++) {
            if (f.origin == null && !f.capacityIndex.containsKey(f.capacityParams.get(i))) {
                ck.diags.error(Code.E0216, f.capacityParamSpans.get(i), "capacity parameter `" + f.capacityParams.get(i)
                    + "` is in no parameter's type, so a call cannot tell what it stands for",
                    "use it as the capacity of a parameter, as in fn f<N>(xs: list[i64; N]) -> list[i64; N]");
            }
        }
        defaults(f);
        if (f.origin == null) {
            usesClause(f);
            limitClauses(f);
            if (f.confirm != null && !f.host) {
                ck.diags.error(Code.E0603, f.confirm, "only a host fn can be `confirm`: the person approves what is asked of the host",
                    "put `confirm` on the host fn that acts, as in host fn pay(to: str[32], cents: i64) -> bool confirm;");
            }
        }
        if (f.origin == null && f.paramVars.stream().noneMatch(v -> Type.isError(v.type))) {
            // A call fixes each type parameter from the arguments, so each must appear in a parameter's type.
            for (int i = 0; i < f.typeParams.size(); i++) {
                Type v = ck.ctx.typeParams.get(f.typeParams.get(i));
                boolean used = false;
                for (LocalVar pv : f.paramVars) used |= mentionsType(pv.type, v);
                if (!used) {
                    ck.diags.error(Code.E0216, f.typeParamSpans.get(i), "type parameter `" + f.typeParams.get(i) + "` is in no parameter's "
                        + "type, so a call cannot tell what it stands for", "use it in a parameter, as in fn first<T>(xs: list[T; _]) -> T");
                }
            }
        }
        if (f.name.equals("main") && (f.params.size() > 1 || f.retRef != null)) {
            ck.diags.error(Code.E0602, f.nameSpan, "`main` must return nothing and take at most one parameter",
                "declare it as fn main() { ... }, or as fn main(input: str[4096]) { ... } to receive the standard input");
        } else if (f.name.equals("main") && f.params.size() == 1) {
            Param p = f.params.get(0);
            if (!f.paramVars.isEmpty() && Checker.holdsWide(f.paramVars.get(0).type)) {
                ck.diags.error(Code.E0602, p.typeRef().span(), "the JSON input of `main` cannot hold an i128 or u128",
                    "take the number as a str field and convert it: i128(s)");
            }
            if (p.mut()) {
                ck.diags.error(Code.E0602, p.span(), "the parameter of `main` must be read-only: it receives the standard input",
                    "declare it as " + p.name() + ": str[4096] (the most bytes of input the program accepts), or as a type "
                        + "the input is JSON of: " + p.name() + ": Config");
            }
        }
        if (!f.ensures.isEmpty() && !(f.ret instanceof Type.Void)) {
            f.resultVar = new LocalVar("result", f.nameSpan, f.ret, false, false, f.locals.size());
            f.locals.add(f.resultVar);
        }
        ck.ctx = saved;
    }

    /** Finds the interfaces each type parameter's bound names, `fn f<T: Priced + Named>` (E0102 for an unknown one). */
    void bounds(FnDecl f) {
        f.boundIfaces.clear();
        for (int i = 0; i < f.typeParams.size(); i++) {
            List<InterfaceDecl> found = new ArrayList<>();
            List<String> names = i < f.bounds.size() ? f.bounds.get(i) : List.of();
            for (int j = 0; j < names.size(); j++) {
                InterfaceDecl d = ck.interfaces.get(names.get(j));
                if (d == null) {
                    if (f.origin == null) {
                        String near = Checker.didYouMean(names.get(j), ck.interfaces.keySet());
                        ck.diags.error(Code.E0102, f.boundSpans.get(i).get(j), "unknown interface `" + names.get(j) + "`",
                            near != null ? near : "declare it: interface " + names.get(j) + " { fn f(x: Self) -> i64; }");
                    }
                } else if (!found.contains(d)) {
                    found.add(d);
                }
            }
            f.boundIfaces.add(found);
        }
    }

    /** The interfaces the type parameter {@code v} is bounded by: none for one of a struct or enum. */
    static List<InterfaceDecl> boundOf(Type.TypeVar v) {
        if (v.owner() instanceof FnDecl f) {
            FnDecl g = f.origin != null ? f.origin : f;
            if (v.index() < g.boundIfaces.size()) return g.boundIfaces.get(v.index());
        }
        return List.of();
    }

    /** The impl of {@code iface} for the type {@code t}, or null. */
    ImplDecl implFor(Type t, InterfaceDecl iface) {
        for (ImplDecl i : ck.impls) if (i.iface == iface && t.equals(i.forType)) return i;
        return null;
    }

    /** Whether values of type {@code t} have the functions of {@code iface}: by an impl, or a bound of a type parameter. */
    boolean hasImpl(Type t, InterfaceDecl iface) {
        if (t instanceof Type.TypeVar v) return boundOf(v).contains(iface);
        return implFor(t, iface) != null;
    }

    void missingImpl(Span at, Type t, InterfaceDecl iface, String what) {
        if (t instanceof Type.TypeVar v) {
            ck.diags.error(Code.E0221, at, what + ", and `" + v.name() + "` is not bounded by " + iface.name,
                "add the bound where `" + v.name() + "` is declared: <" + v.name() + ": " + iface.name + ">");
        } else {
            FnDecl op = iface.ops.isEmpty() ? null : iface.ops.get(0);
            ck.diags.error(Code.E0221, at, what + ", and " + t + " has no impl of " + iface.name,
                "write one: impl " + iface.name + " for " + t + " { "
                    + (op == null ? "" : op.name + " = my_" + op.name + "; ") + "}");
        }
    }

    /** The type of a function of an interface: its parameters and result with {@code self} for `Self`. */
    static Type opType(Type t, FnDecl op, Type self) {
        return Type.substituteTypes(t, op.iface, Map.of(0, self));
    }

    /** Resolves the types of a function of an interface, and checks what an interface allows (E0222). */
    void opSignature(FnDecl op) {
        signature(op);
        Type self = new Type.TypeVar("Self", 0, op.iface);
        if (op.paramVars.isEmpty() || !self.equals(op.paramVars.get(0).type)) {
            ck.diags.error(Code.E0222, op.nameSpan, "the first parameter of `" + op.name + "` must be of type Self, the type "
                + "an impl is for", "write fn " + op.name + "(x: Self" + (op.params.isEmpty() ? "" : ", ...") + ")");
        }
        for (int i = 0; i < op.params.size(); i++) {
            Param p = op.params.get(i);
            Type t = op.paramVars.get(i).type;
            String why = p.mut() ? "cannot be `mut`" : p.def() != null ? "cannot have a default" : Checker.hasFunction(t)
                ? "cannot be a function" : Type.hasAnyCapacity(t) ? "needs fixed capacities, not `_`" : p.untrusted()
                ? "cannot be `untrusted`" : null;
            if (why != null) {
                ck.diags.error(Code.E0222, p.span(), "a parameter of an interface's function " + why,
                    "an interface's functions take read-only values of fixed types, such as " + p.name() + ": Self or "
                        + p.name() + ": str[64]; one that changes a value returns the new one: fn " + op.name + "(x: Self) -> Self;");
            }
        }
        if (Checker.hasFunction(op.ret) || Type.hasAnyCapacity(op.ret)) {
            ck.diags.error(Code.E0222, op.retRef.span(), "an interface's function returns a value of a fixed type",
                "write the most it holds, e.g. str[64]");
        }
    }

    /** Checks an impl and binds each function of its interface to the function of the program it names. */
    void impl(ImplDecl d) {
        ck.ctx = new Checker.Ctx();
        ck.enterScope(d);
        ck.ctx.typeParams = new HashMap<>();
        InterfaceDecl iface = ck.interfaces.get(d.name);
        if (iface == null) {
            String near = Checker.didYouMean(d.name, ck.interfaces.keySet());
            ck.diags.error(Code.E0102, d.span, "unknown interface `" + d.name + "`",
                near != null ? near : "declare it: interface " + d.name + " { fn f(x: Self) -> i64; }");
            return;
        }
        d.iface = iface;
        ck.visible(iface, d.span);
        Type t = ck.resolveType(d.forRef);
        if (Type.isError(t)) return;
        if (Type.hasAnyCapacity(t) || Checker.hasFunction(t)) {
            ck.diags.error(Code.E0222, d.forRef.span(), "an impl is for a type of fixed capacities", "write the capacity, e.g. str[64]");
            return;
        }
        ImplDecl other = implFor(t, iface);
        if (other != null) {
            ck.diags.error(Code.E0222, d.span, t + " has an impl of " + iface.name + " already",
                "one type has one impl of an interface; remove one of them");
            return;
        }
        d.forType = t;
        for (ImplBinding b : d.bindings) {
            FnDecl op = iface.op(b.op());
            if (op == null) {
                List<String> names = iface.ops.stream().map(o -> o.name).toList();
                String near = Checker.didYouMean(b.op(), names);
                ck.diags.error(Code.E0222, b.opSpan(), iface.name + " has no function `" + b.op() + "`",
                    near != null ? near : "its functions: " + String.join(", ", names));
                continue;
            }
            if (d.fns.containsKey(op)) {
                ck.diags.error(Code.E0222, b.opSpan(), "`" + b.op() + "` is bound twice", "bind each function once");
                continue;
            }
            FnDecl fn = ck.fns.get(b.fn());
            if (fn == null) {
                String near = Checker.didYouMean(b.fn(), ck.fns.keySet());
                ck.diags.error(Code.E0102, b.fnSpan(), "unknown function `" + b.fn() + "`",
                    near != null ? near : "declare it: " + opText(op, t, b.fn()) + " { ... }");
                continue;
            }
            ck.visible(fn, b.fnSpan());
            signature(fn);
            boolean ok = fn.typeParams.isEmpty() && !fn.generic() && fn.params.size() == op.params.size()
                && opType(op.ret, op, t).equals(fn.ret);
            for (int i = 0; ok && i < fn.params.size(); i++) {
                ok = !fn.params.get(i).mut() && opType(op.paramVars.get(i).type, op, t).equals(fn.paramVars.get(i).type);
            }
            if (!ok) {
                ck.diags.error(Code.E0222, b.fnSpan(), "`" + fn.name + "` is not " + iface.name + "'s `" + op.name + "` for " + t,
                    "it needs exactly this signature: " + opText(op, t, fn.name) + "; found " + ck.signatureText(fn));
                continue;
            }
            d.fns.put(op, fn);
        }
        List<String> missing = new ArrayList<>();
        for (FnDecl op : iface.ops) {
            if (!d.fns.containsKey(op) && d.bindings.stream().noneMatch(b -> b.op().equals(op.name))) missing.add(op.name);
        }
        if (!missing.isEmpty()) {
            ck.diags.error(Code.E0222, d.span, "impl " + iface.name + " for " + t + " binds no function to " + String.join(", ", missing),
                "bind each: " + missing.get(0) + " = my_" + missing.get(0) + ";");
        }
    }

    /** `fn name(x: Item) -> i64`: the signature a function bound to {@code op} for {@code t} has. */
    static String opText(FnDecl op, Type t, String name) {
        List<String> ps = new ArrayList<>();
        for (int i = 0; i < op.params.size(); i++) ps.add(op.params.get(i).name() + ": " + opType(op.paramVars.get(i).type, op, t));
        Type r = opType(op.ret, op, t);
        return "fn " + name + "(" + String.join(", ", ps) + ")" + (r instanceof Type.Void ? "" : " -> " + r);
    }

    /**
     * `cost(x)`, a function of an interface: the function the impl for x's type names; or, with x of a type parameter
     * bounded by the interface in a function checked as written, a call whose arguments are checked against the
     * interface (its instances call the impl's function).
     */
    Type opCall(Call c, FnDecl op) {
        c.op = op;
        ck.visible(op.iface, c.nameSpan);
        if (c.args.size() != op.params.size()) {
            for (Arg a : c.args) ck.expr(a.expr(), null);
            return ck.error(Code.E0204, c.span, "`" + op.name + "` takes " + op.params.size() + " argument(s) but " + c.args.size()
                + " were given", "signature: " + opText(op, new Type.TypeVar("Self", 0, op.iface), op.name));
        }
        // What the first argument is decides which function runs: found once, quietly, then checked as the call's.
        Diagnostics saved = ck.diags;
        ck.diags = new Diagnostics(saved.source());
        Type self = ck.expr(c.args.get(0).expr(), null);
        ck.diags = saved;
        if (Type.isError(self)) {
            for (Arg a : c.args) ck.expr(a.expr(), null);
            return Type.ERROR;
        }
        if (!(self instanceof Type.TypeVar)) {
            ImplDecl impl = implFor(self, op.iface);
            FnDecl target = impl == null ? null : impl.fns.get(op);
            if (target == null) {
                for (Arg a : c.args) ck.expr(a.expr(), null);
                if (impl == null) missingImpl(c.args.get(0).span(), self, op.iface, "`" + op.name + "` is " + op.iface.name + "'s");
                return Type.ERROR;
            }
            Type t = ck.callFunction(c, target);
            c.op = op;
            return t;
        }
        if (!hasImpl(self, op.iface)) {
            for (Arg a : c.args) ck.expr(a.expr(), null);
            missingImpl(c.args.get(0).span(), self, op.iface, "`" + op.name + "` is " + op.iface.name + "'s");
            return Type.ERROR;
        }
        for (int i = 0; i < c.args.size(); i++) {
            Arg a = c.args.get(i);
            Type want = opType(op.paramVars.get(i).type, op, self);
            if (a.mut()) ck.extraMut(a, "parameter `" + op.params.get(i).name() + "` of `" + op.name + "` is not `mut`",
                "remove `mut`; the value is passed read-only");
            Type at = ck.expr(a.expr(), ck.argExpected(want, a.expr()));
            if (!Type.bind(want, at, false, new HashMap<>())) ck.mismatch(a.expr(), at, want);
        }
        c.given = c.args.size();
        ck.checkMutCallPosition(c, op.ret);
        return opType(op.ret, op, self);
    }

    /**
     * The default values of {@code f}'s parameters, each a constant of the parameter's type: allowed on read-only
     * parameters of fixed types, and needed on every parameter after one with a default, since a call leaves out
     * arguments from the end only. An instance has those of the function it copies.
     */
    void defaults(FnDecl f) {
        if (f.origin != null) {
            f.defaults.addAll(f.origin.defaults);
            return;
        }
        Param firstDefault = null;
        boolean reported = false;
        for (int i = 0; i < f.params.size(); i++) {
            Param p = f.params.get(i);
            LocalVar v = f.paramVars.get(i);
            if (p.def() == null) {
                f.defaults.add(null);
                if (firstDefault != null && !reported) {
                    reported = true;
                    ck.diags.error(Code.E0218, p.span(), "parameter `" + p.name() + "` has no default value, but `" + firstDefault.name()
                            + "` before it has one",
                        "a call leaves out arguments from the end only: move `" + p.name() + "` before `" + firstDefault.name()
                            + "`, or give it a default too");
                }
                continue;
            }
            if (firstDefault == null) firstDefault = p;
            String bad = null;
            if (p.mut()) {
                bad = "a `mut` parameter refers to the caller's variable, so it has no default value";
            } else if (v.type instanceof Type.FnT) {
                bad = "a parameter of a function type has no default value";
            } else if (Type.hasTypeVar(v.type) || Type.hasAnyCapacity(v.type)) {
                bad = "`" + p.name() + "` has a type that each call fixes (" + v.type + "), so it has no default value";
            } else if (f.name.equals("main")) {
                bad = "the parameter of `main` receives the standard input, so it has no default value";
            }
            if (bad != null) {
                ck.diags.error(Code.E0218, p.def().span, bad, "remove ` = " + ck.exprText(p.def()) + "`");
                f.defaults.add(null);
                continue;
            }
            ConstDecl c = new ConstDecl(p.def().span, p.name(), p.typeRef(), p.def());
            c.defaultOf = f;
            c.scope = f.scope;
            if (Type.isError(v.type)) {
                // Its type was reported already; a call that leaves it out is no error of its own.
                c.state = State.DONE;
            } else {
                int[] savedCapacities = ck.paramCapacities;
                ck.paramCapacities = null;
                ck.ensureConst(c);
                ck.paramCapacities = savedCapacities;
            }
            f.defaults.add(c);
            ck.defaultValues.add(c);
        }
    }

    /** How messages name a constant: `N`, or the default value of a parameter. */
    static String constLabel(ConstDecl c) {
        if (c.fieldOf != null) return "the default value of field `" + c.name + "` of `" + c.fieldOf.name + "`";
        return c.defaultOf == null ? "constant `" + c.name + "`"
            : "the default value of parameter `" + c.name + "` of `" + c.defaultOf.name + "`";
    }

    /** Whether the type variable {@code v} occurs in {@code t}. */
    static boolean mentionsType(Type t, Type v) {
        if (t.equals(v)) return true;
        return switch (t) {
            case Type.ListT l -> mentionsType(l.elem(), v);
            case Type.ArrayT a -> mentionsType(a.elem(), v);
            case Type.TupleT tt -> tt.elems().stream().anyMatch(e -> mentionsType(e, v));
            case Type.MapT m -> mentionsType(m.key(), v) || mentionsType(m.value(), v);
            case Type.SetT st -> mentionsType(st.elem(), v);
            case Type.DequeT d -> mentionsType(d.elem(), v);
            case Type.FnT fn -> fn.params().stream().anyMatch(e -> mentionsType(e, v)) || mentionsType(fn.ret(), v);
            case Type.StructT st -> Type.typeArgs(st).stream().anyMatch(e -> mentionsType(e, v));
            case Type.EnumT et -> Type.typeArgs(et).stream().anyMatch(e -> mentionsType(e, v));
            default -> false;
        };
    }

    /** The names of a function's type parameters: distinct, and none of them a type's or a constant's. */
    void checkTypeParams(FnDecl f) {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < f.typeParams.size(); i++) ck.typeParamName(f.typeParams.get(i), f.typeParamSpans.get(i), !seen.add(f.typeParams.get(i)));
        if (f.tool && !f.typeParams.isEmpty()) {
            ck.diags.error(Code.E0601, f.typeParamSpans.get(0), "a tool cannot have type parameters",
                "callers send JSON values of fixed types; have the tool call a generic function of your own");
        }
        if (f.name.equals("main") && !f.typeParams.isEmpty()) {
            ck.diags.error(Code.E0602, f.typeParamSpans.get(0), "`main` cannot have type parameters");
        }
        if (f.priv && (f.tool || f.host || f.name.equals("main"))) {
            String what = f.tool ? "a tool" : f.host ? "a host fn" : "`main`";
            ck.diags.error(Code.E0109, f.nameSpan, what + " cannot be `priv`", f.tool
                ? "a tool is for the agent that calls it, which no file's privacy limits; remove `priv`"
                : f.host ? "the host answers it for every file; remove `priv`" : "`main` is where a run starts; remove `priv`");
        }
    }

    /**
     * `-> untrusted<web> T` names the one source a host fn's reply is from, and `body: untrusted<web, email> str[N]` the
     * sources a host fn's parameter takes: each the source of some host fn's reply (E0603).
     */
    void untrustedSources() {
        Set<String> sources = new TreeSet<>();
        for (FnDecl f : ck.fns.values()) if (f.host && !f.replySource.isEmpty()) sources.add(f.replySource);
        for (FnDecl f : ck.fns.values()) {
            if (f.replySources != null) {
                ck.diags.error(Code.E0603, f.untrustedReply, "a host fn's reply comes from one source, and this names "
                    + f.replySources.size() + ": " + String.join(", ", f.replySources),
                    "name the one it is from, as in -> untrusted<" + f.replySources.get(0) + "> T");
            }
            if (!f.host) continue;
            for (Param p : f.params) {
                Set<String> seen = new HashSet<>();
                for (String s : p.sources()) {
                    if (!seen.add(s)) {
                        ck.diags.error(Code.E0603, p.untrustedSpan(), "`" + p.name() + "` names source `" + s + "` twice", "name it once");
                    } else if (!sources.contains(s)) {
                        String near = Checker.didYouMean(s, sources);
                        ck.diags.error(Code.E0603, p.untrustedSpan(), "`" + p.name() + "` takes outside data from source `" + s
                                + "`, but no host fn's reply is untrusted<" + s + ">",
                            near != null ? near : sources.isEmpty()
                                ? "name the source of a host fn's reply: host fn fetch(url: str[256]) -> untrusted<" + s + "> str[1024];"
                                : "the sources are " + String.join(", ", sources));
                    }
                }
            }
        }
    }

    /** `uses fetch, ns.send`: each name a host fn, listed once; a host fn itself has no such clause (SPEC §10.4). */
    void usesClause(FnDecl f) {
        if (f.uses == null) return;
        if (f.host) {
            ck.diags.error(Code.E0804, f.uses.get(0).span(), "a host fn has no `uses` clause: it is what the program's functions use",
                "remove it, and list host fn " + f.name + " in the `uses` of the tools that may call it");
            return;
        }
        for (UsedFn u : f.uses) {
            FnDecl h;
            if (u.qualifier() == null) {
                h = ck.fns.get(u.name());
            } else {
                Integer sc = ck.qualifierScope(u.qualifier(), u.span());
                if (sc == null) continue;
                h = ck.fns.in(sc, u.name());
            }
            String written = u.qualifier() == null ? u.name() : u.qualifier() + "." + u.name();
            if (h == null) {
                List<String> hosts = new ArrayList<>();
                for (FnDecl g : ck.fns.values()) if (g.host && (g.scope == ck.ctx.scope || u.qualifier() != null)) hosts.add(g.name);
                String near = Checker.didYouMean(u.name(), hosts);
                ck.diags.error(Code.E0804, u.span(), "`uses` names `" + written + "`, which is no host fn here",
                    near != null ? near : "list host fns, each declared as host fn " + u.name() + "(...) -> T;");
            } else if (!h.host) {
                ck.diags.error(Code.E0804, u.span(), "`" + written + "` is a function of the program, not a host fn",
                    "`uses` lists only host fns: what the functions it calls reach counts, and they need no listing");
            } else if (f.usesFns.contains(h)) {
                ck.diags.error(Code.E0804, u.span(), "`uses` names `" + written + "` twice", "list it once");
            } else {
                ck.visible(h, u.span());
                f.usesFns.add(h);
            }
        }
    }

    /**
     * `limit calls <= 3` and `limit sum(cents) <= 10000` on a host fn: the most calls one run may make of it, and the most
     * that the values of an integer parameter, each counted as its absolute value, may add up to over one run.
     */
    void limitClauses(FnDecl f) {
        boolean calls = false;
        Set<Integer> summed = new HashSet<>();
        for (Expr e : f.limits) {
            if (!f.host) {
                ck.diags.error(Code.E0805, e.span, "only a host fn has limits: they bound what one run asks of the host",
                    "put the limit on the host fn this function calls; bound this function's own work with requires");
                return;
            }
            String hint = "write limit calls <= N, or limit sum(p) <= N for an integer parameter p, N a constant";
            if (!(e instanceof Binary b) || b.op != BinOp.LE) {
                ck.diags.error(Code.E0805, e.span, "a limit is `calls <= N` or `sum(p) <= N`", hint);
                continue;
            }
            int param;
            if (b.left instanceof Name n && n.name.equals("calls")) {
                if (calls) {
                    ck.diags.error(Code.E0805, e.span, "host fn `" + f.name + "` has two limits on its calls", "keep the smaller one");
                    continue;
                }
                calls = true;
                param = -1;
            } else if (b.left instanceof Call c && c.name.equals("sum") && c.args.size() == 1 && c.args.get(0).expr() instanceof Name n
                && !c.args.get(0).mut()) {
                param = -1;
                for (int i = 0; i < f.paramVars.size(); i++) if (f.paramVars.get(i).name.equals(n.name)) param = i;
                if (param < 0) {
                    ck.diags.error(Code.E0805, n.span, "host fn `" + f.name + "` has no parameter `" + n.name + "`", hint);
                    continue;
                }
                Type pt = f.paramVars.get(param).type;
                if (!Type.isInt(pt) || Type.holdsSecret(pt) || Checker.wide(pt)) {
                    if (!Type.isError(pt)) {
                        ck.diags.error(Code.E0805, n.span, "sum(" + n.name + ") adds up an integer parameter, and `" + n.name + "` is "
                            + pt, "limit the number of calls instead: limit calls <= N");
                    }
                    continue;
                }
                if (!summed.add(param)) {
                    ck.diags.error(Code.E0805, e.span, "host fn `" + f.name + "` has two limits on sum(" + n.name + ")",
                        "keep the smaller one");
                    continue;
                }
            } else {
                ck.diags.error(Code.E0805, b.left.span, "a limit bounds `calls` or `sum(p)`, p an integer parameter", hint);
                continue;
            }
            long max = limitValue(b.right);
            if (max >= 0) f.hostLimits.add(new HostLimit(param, max, e.span));
        }
    }

    /** The value of the constant on the right of a limit, from 0 up; -1 after reporting why it is none. */
    long limitValue(Expr e) {
        int before = ck.diags.errorCount();
        Type t = ck.expr(e, Type.I64);
        if (ck.diags.errorCount() != before || Type.isError(t)) return -1;
        if (!Type.isInt(t) || !Checker.isConst(e) || Checker.wide(t)) {
            ck.diags.error(Code.E0805, e.span, "a limit is an i64 constant, found " + (Type.isInt(t) ? "a value computed when the program runs" : t),
                "use an integer literal or a `const`, e.g. const MAX_CALLS: i64 = 3;");
            return -1;
        }
        Object v = ck.evalConst(e);
        if (v == null) return -1;
        long n = (Long) v;
        if (n < 0) {
            ck.diags.error(Code.E0805, e.span, "a limit is 0 or more, found " + (Type.kind(t) == PrimKind.U64 ? Long.toUnsignedString(n) : n),
                "write the most the run may ask for");
            return -1;
        }
        return n;
    }

    /** A host fn's parameter is sent to the host as JSON: read-only, of a type with fixed capacities and no functions. */
    void hostParam(Param p, Type t) {
        if (p.mut()) {
            ck.diags.error(Code.E0603, p.span(), "a host fn cannot take `mut` parameters",
                "the host receives a JSON copy of each argument; have the host fn return the new value instead");
        } else if (Checker.hasFunction(t) || Type.hasAnyCapacity(t)) {
            ck.diags.error(Code.E0603, p.typeRef().span(), "a host fn's parameters are sent as JSON, of types with fixed capacities "
                + "and no functions", "write the most it may hold, e.g. " + p.name() + ": "
                + t.toString().replace("_", t instanceof Type.Str ? "256" : "16"));
        }
    }

    void enterFn(FnDecl f) {
        ck.ctx = new Checker.Ctx();
        ck.enterScope(f);
        ck.ctx.routine = f;
        ck.ctx.fn = f;
        ck.ctx.typeParams = ck.typeParamsOf(f);
    }

    /**
     * Moves the names of `fn f<T, N>` that stand for a capacity, those written where a parameter's type has a capacity
     * or length (`list[T; N]`), from its type parameters to its capacity parameters.
     */
    void splitCapacityParams(FnDecl f) {
        Set<String> caps = new HashSet<>();
        for (Param p : f.params) capacityNames(p.typeRef(), caps);
        if (f.retRef != null) capacityNames(f.retRef, caps);
        for (int i = f.typeParams.size() - 1; i >= 0; i--) {
            if (caps.contains(f.typeParams.get(i))) {
                if (i < f.bounds.size()) {
                    if (!f.bounds.get(i).isEmpty() && f.origin == null) {
                        ck.diags.error(Code.E0222, f.boundSpans.get(i).get(0), "`" + f.typeParams.get(i) + "` stands for a "
                            + "capacity, which has no bound", "a bound is for a type parameter: fn f<T: Priced>(xs: list[T; _])");
                    }
                    f.bounds.remove(i);
                    f.boundSpans.remove(i);
                }
                f.capacityParams.add(0, f.typeParams.remove(i));
                f.capacityParamSpans.add(0, f.typeParamSpans.remove(i));
            }
        }
    }

    /** The number of variants of an enum whose variants carry no values, or null for any other type. */
    static Integer flagCount(Type t) {
        if (!(t instanceof Type.EnumT et) || !et.decl().generics.params.isEmpty()) return null;
        for (Variant v : et.decl().variants) if (!v.payloadRefs.isEmpty()) return null;
        return et.decl().variants.size();
    }

    /** The plain names written as a capacity or length anywhere in a type. */
    static void capacityNames(TypeRef r, Set<String> out) {
        java.util.function.Consumer<Expr> cap = e -> {
            if (e instanceof Name n) out.add(n.name);
        };
        switch (r) {
            case StrRef s -> cap.accept(s.cap());
            case ListRef l -> {
                cap.accept(l.cap());
                capacityNames(l.elem(), out);
            }
            case ArrayRef a -> {
                cap.accept(a.len());
                capacityNames(a.elem(), out);
            }
            case MapRef m -> {
                cap.accept(m.cap());
                capacityNames(m.key(), out);
                capacityNames(m.value(), out);
            }
            case SetRef s -> {
                cap.accept(s.cap());
                capacityNames(s.elem(), out);
            }
            case DequeRef d -> {
                cap.accept(d.cap());
                capacityNames(d.elem(), out);
            }
            case TupleRef t -> t.elems().forEach(e -> capacityNames(e, out));
            case FnRef fr -> {
                fr.params().forEach(e -> capacityNames(e, out));
                if (fr.ret() != null) capacityNames(fr.ret(), out);
            }
            case NamedRef n -> n.args().forEach(e -> capacityNames(e, out));
            case PrimRef p -> { }
        }
    }

    /**
     * The capacity that the name of a capacity parameter of the function being checked stands for: in an instance, its
     * value; as written, the `_` it stands for, which the parameters' types give it, the first of them that names it
     * taking the next. {@link #NOT_CAPACITY} if the name is no capacity parameter here.
     */
    int namedCapacity(String name) {
        FnDecl f = ck.ctx.fn;
        if (f == null || !f.capacityParams.contains(name)) return Checker.NOT_CAPACITY;
        Integer i = f.capacityIndex.get(name);
        if (i == null && ck.paramCapacities != null) {
            i = Type.anyCapacity(ck.paramCapacities[0]++);
            f.capacityIndex.put(name, i);
        }
        if (i == null) return Checker.BAD_SIZE;
        // In an instance's body the capacities are known; its parameters' types are substituted after they resolve.
        if (f.origin != null && ck.paramCapacities == null && -1 - i < f.capacities.size()) return f.capacities.get(-1 - i);
        return i;
    }

    /**
     * E0201 for an argument that gives a capacity parameter of {@code f} another value than an argument before it did:
     * `same(a, b)` with a: str[4] and b: str[8] for fn same<N>(a: str[N], b: str[N]). Whether it was one.
     */
    boolean capacityConflict(FnDecl f, Arg a, Type want, Type at, Map<Integer, Integer> caps) {
        int[] idx = topCapacity(want);
        int[] got = topCapacity(at);
        if (idx == null || got == null || idx[0] >= 0 || got[0] < 0) return false;
        Integer before = caps.get(-1 - idx[0]);
        String name = null;
        for (Map.Entry<String, Integer> e : f.capacityIndex.entrySet()) if (e.getValue() == idx[0]) name = e.getKey();
        if (before == null || name == null || before == got[0]) return false;
        ck.diags.error(Code.E0201, a.span(), "capacity parameter `" + name + "` of `" + f.name + "` is " + before
                + " from an argument before this one, but this one gives it " + got[0],
            "the arguments must have the same capacity there; widen the smaller with a conversion such as "
                + at.toString().replace(String.valueOf(got[0]), String.valueOf(Math.max(before, got[0]))) + "(...)");
        return true;
    }

    /** The capacity of a str, list, map or set, or the length of an array, as a one-element array; null for others. */
    static int[] topCapacity(Type t) {
        return switch (t) {
            case Type.Str s -> new int[] {s.cap()};
            case Type.ListT l -> new int[] {l.cap()};
            case Type.ArrayT a -> new int[] {a.len()};
            case Type.MapT m -> new int[] {m.cap()};
            case Type.SetT s -> new int[] {s.cap()};
            case Type.DequeT d -> new int[] {d.cap()};
            default -> null;
        };
    }

    /**
     * The type of the field {@code name} of the struct that the place {@code holder} (a variable, or a field of one) holds,
     * found without reporting anything; null if it has none.
     */
    Type fieldType(Expr holder, String name) {
        Type t = null;
        if (holder instanceof Name n && ck.lookupLocal(n.name) != null) t = ck.lookupLocal(n.name).type;
        if (holder instanceof FieldAccess f) t = fieldType(f.target, f.name);
        if (!(t instanceof Type.StructT st)) return null;
        int i = st.decl().fieldIndex(name);
        return i < 0 ? null : st.decl().fields.get(i).type;
    }

    /** `callee(args)`: a call of the function value that callee gives, which the program decides when it runs. */
    Type callValue(CallValue c) {
        if (c.callee instanceof FieldAccess fa && !(fa.target instanceof Name n && ck.lookupLocal(n.name) == null)) {
            // xs[0].abs(): no field holds a function there, so it reads as a method, which ALang has none of.
            Type target = ck.expr(fa.target, null);
            boolean field = target instanceof Type.StructT st && st.decl().fieldIndex(fa.name) >= 0;
            if (!field) {
                for (Arg a : c.args) ck.expr(a.expr(), null);
                if (!Type.isError(target)) {
                    String receiver = ck.exprText(fa.target);
                    String mut = ck.modifiesFirstArgument(fa.name) ? "mut " : "";
                    ck.diags.error(Code.E0102, c.span, "there are no methods: `" + receiver + "." + fa.name + "(...)` is not valid",
                        "pass the value as the first argument: " + fa.name + "(" + mut + receiver + (c.args.isEmpty() ? "" : ", ...") + ")");
                }
                return Type.ERROR;
            }
        }
        Type t = ck.expr(c.callee, null);
        if (!(t instanceof Type.FnT ft)) {
            for (Arg a : c.args) ck.expr(a.expr(), null);
            if (!Type.isError(t)) {
                ck.diags.error(Code.E0102, c.callee.span, "`" + ck.exprText(c.callee) + "` is a " + t + ", not a function",
                    "only a function value can be called: a variable, field or element of a type such as fn(i64) -> i64");
            }
            return Type.ERROR;
        }
        if (fnTypeArgs(c.args, c.span, ck.exprText(c.callee), ft) && ck.ctx.routine != null) ck.ctx.routine.dynamicCalls.add(ft);
        return ft.ret();
    }

    /** The arguments of a call (at span) of `name`, a function value of type ft: false after E0204 if there are too few or many. */
    boolean fnTypeArgs(List<Arg> args, Span span, String name, Type.FnT ft) {
        if (args.size() != ft.params().size()) {
            ck.diags.error(Code.E0204, span, "`" + name + "` takes " + ft.params().size() + " argument(s) but " + args.size()
                + " were given", "its type: " + ft);
            for (Arg a : args) ck.expr(a.expr(), null);
            return false;
        }
        for (int i = 0; i < args.size(); i++) {
            Arg a = args.get(i);
            ck.noMut(a);
            Type want = ft.params().get(i);
            ck.requireAssignable(a.expr(), ck.expr(a.expr(), want), want);
        }
        return true;
    }

    /** E0203 for a builtin that orders values given values with functions in them, which have no order. */
    void unordered(Call c, Builtin b) {
        boolean orders = switch (b) {
            case SORT, COMPARE, BINARY_SEARCH, LOWER_BOUND, UPPER_BOUND, IS_SORTED, MIN, MAX, MIN_INDEX, MAX_INDEX, NEXT_PERMUTATION,
                 FREQUENCIES -> true;
            case HEAP_PUSH, HEAP_POP -> c.fnArg == null && c.fnArgLocal == null;
            default -> false;
        };
        Type t = c.args.isEmpty() ? null : c.args.get(0).expr().type;
        if (b == Builtin.SORT_BY_KEY) {
            orders = true;
            t = c.fnArg != null ? c.fnArg.ret : c.fnArgLocal != null && c.fnArgLocal.type instanceof Type.FnT ft ? ft.ret() : null;
        }
        if (orders && t != null && Checker.hasFunction(t)) {
            ck.diags.error(Code.E0203, c.span, b.name + "() orders values, and functions have no order",
                b == Builtin.SORT_BY_KEY ? "give it a key without functions in it" : "order them with sort_by and a function of your own, "
                    + "or by something else in them");
        }
    }

    static Type.FnT fnType(FnDecl f) {
        return f.fnType();
    }

    /** Notes that the program uses {@code f} as a value: a call of a function value of its type may call it. */
    void escape(FnDecl f) {
        if (f != null && !ck.program.functionValues.contains(f)) ck.program.functionValues.add(f);
    }

    /**
     * The function {@code d} as a value at {@code at}, `let f: fn(i64) -> i64 = inc;`: d itself, or for one that takes
     * any capacity, type or function, its instance for the function type expected there. Null after reporting why it
     * cannot be one, and in a function checked as written whose types are not known yet.
     */
    FnDecl fnValue(Expr at, FnDecl d, Type expected) {
        signature(d);
        if (d.paramVars.stream().anyMatch(v -> v.byRef)) {
            ck.diags.error(Code.E0201, at.span, "`" + d.name + "` has `mut` parameters, which a function value cannot have",
                "use a function whose parameters are read-only and that returns its result");
            return null;
        }
        if (!d.generic()) {
            escape(d);
            return d;
        }
        if (!(expected instanceof Type.FnT want)) {
            ck.diags.error(Code.E0201, at.span, "`" + d.name + "` takes any capacity, type or function, so as a value it needs a "
                    + "function type to take", "give it one: let f: fn(list[i64; 8]) -> i64 = " + d.name + ";");
            return null;
        }
        Map<Integer, Integer> caps = new HashMap<>();
        Map<Integer, Type> types = new HashMap<>();
        boolean ok = want.params().size() == d.paramVars.size();
        for (int i = 0; ok && i < want.params().size(); i++) {
            ok = Type.bind(d.paramVars.get(i).type, want.params().get(i), true, caps, d, types);
        }
        ok = ok && Type.bind(d.ret, want.ret(), true, caps, d, types);
        if (!ok) {
            ck.diags.error(Code.E0201, at.span, "`" + d.name + "` cannot be " + want);
            return null;
        }
        // A parameter whose type failed to resolve (reported where it is declared) binds nothing: there is no instance.
        if (ck.asWritten() || d.paramVars.stream().anyMatch(p -> Type.isError(p.type))) return null;
        List<Integer> known = new ArrayList<>();
        int nc = Checker.anyCapacities(d);
        for (int i = 0; i < nc; i++) {
            if (caps.get(i) == null || caps.get(i) < 0) return null;
            known.add(caps.get(i));
        }
        List<Type> typeArgs = new ArrayList<>();
        for (int i = 0; i < d.typeParams.size(); i++) {
            if (types.get(i) == null) return null;
            typeArgs.add(types.get(i));
        }
        List<FnDecl> fnArgs = new ArrayList<>(java.util.Collections.nCopies(d.params.size(), (FnDecl) null));
        FnDecl inst = ck.instance(d, known, typeArgs, fnArgs);
        escape(inst);
        return inst;
    }

    /** A capacity or length of a type: `_`, a capacity parameter, or a constant; BAD_SIZE after reporting an error. */
    int capacity(Expr cap, Span span, String written, String what) {
        if (cap == null) return ck.anyCapacity(span, written);
        if (cap instanceof Name n && ck.lookupLocal(n.name) == null) {
            int c = namedCapacity(n.name);
            if (c != Checker.NOT_CAPACITY) {
                n.type = Type.I64;
                return c;
            }
        }
        return ck.typeSize(cap, what);
    }

    void body(FnDecl f) {
        enterFn(f);
        Map<String, LocalVar> params = new HashMap<>();
        for (LocalVar v : f.paramVars) params.putIfAbsent(v.name, v);
        ck.ctx.scopes.push(params);
        ck.ctx.inContract = true;
        for (Expr r : f.requires) ck.statements.condition(r, "requires");
        ck.ctx.inEnsures = true;
        for (Expr e : f.ensures) ck.statements.condition(e, "ensures");
        ck.ctx.inEnsures = false;
        ck.ctx.inContract = false;
        boolean jumps = ck.statements.block(f.body);
        // A host fn has no body to return from: the host's reply is its result.
        if (!jumps && !f.host && !(f.ret instanceof Type.Void) && !Type.isError(f.ret)) {
            ck.diags.error(Code.E0301, f.nameSpan, "function `" + f.name + "` does not return a value on every path",
                "add `return <" + f.ret + ">;` at the end of the function (loops never count as returning)");
        }
        ck.ctx.scopes.pop();
    }

    void testBody(TestDecl t) {
        ck.ctx = new Checker.Ctx();
        ck.enterScope(t);
        ck.ctx.routine = t;
        hostBindings(t);
        ck.ctx.scopes.push(new HashMap<>());
        ck.statements.block(t.body);
        ck.ctx.scopes.pop();
    }

    /**
     * `test "..." with price = fixed_price { }`: each name before `=` is a host fn, bound once, and each after it a
     * function of the program of exactly its type, which its calls run in this test. The host fn calls it, for the
     * recursion check: fixed_price may not call back into what calls price.
     */
    void hostBindings(TestDecl t) {
        for (HostBinding b : t.bindings) {
            FnDecl h = ck.fns.get(b.host());
            FnDecl impl = ck.fns.get(b.fn());
            ck.visible(impl, b.fnSpan());
            if (h == null || !h.host) {
                ck.diags.error(Code.E0604, b.hostSpan(), "`" + b.host() + "` is not a host fn",
                    "`with` binds a function declared `host fn " + b.host() + "(...) -> T;` to one of your own");
            } else if (t.hosts.containsKey(h)) {
                ck.diags.error(Code.E0604, b.hostSpan(), "host fn `" + b.host() + "` is bound twice in this test", "bind it once");
            } else if (impl == null) {
                ck.diags.error(Code.E0604, b.fnSpan(), "unknown function `" + b.fn() + "`",
                    "declare fn " + b.fn() + " with the parameters and result of host fn " + h.name + ": " + h.fnType());
            } else if (impl.host) {
                ck.diags.error(Code.E0604, b.fnSpan(), "`" + b.fn() + "` is a host fn too, which has no body to run",
                    "bind `" + b.host() + "` to a function with a body");
            } else if (!impl.typeParams.isEmpty() || impl.generic() || impl.params.stream().anyMatch(Param::mut)
                || !impl.fnType().equals(h.fnType())) {
                ck.diags.error(Code.E0604, b.fnSpan(), "`" + b.fn() + "` has type " + impl.fnType() + ", but host fn `" + h.name
                    + "` has type " + h.fnType(), "give " + b.fn() + " exactly the parameter types and result of " + h.name
                    + ", with fixed capacities and no `mut`");
            } else {
                t.hosts.put(h, impl);
                h.callees.add(impl);
            }
        }
    }

    /** ", through a function value" when a step of the cycle is a call of a function value, else "". */
    String throughValue(List<FnDecl> cycle) {
        for (int i = 0; i + 1 < cycle.size(); i++) {
            Set<FnDecl> d = ck.dynamicEdges.get(cycle.get(i));
            FnDecl next = cycle.get(i + 1);
            if (d != null && (d.contains(next) || d.stream().anyMatch(x -> x.origin == next))) return ", through a function value";
        }
        return "";
    }

    /**
     * A call of a function value may call any function of its type that the program uses as a value: each is a callee
     * of the routine that makes such a call, for the recursion check and the memory bound.
     */
    void dynamicCallees() {
        List<Routine> routines = new ArrayList<>(ck.program.itemsOf(Routine.class));
        for (FnDecl f : ck.fns.values()) routines.addAll(f.instances.values());
        for (Routine r : routines) {
            for (Type.FnT ft : r.dynamicCalls) {
                for (FnDecl v : ck.program.functionValues) {
                    if (fnType(v).equals(ft) && r.callees.add(v)) ck.dynamicEdges.computeIfAbsent(r, k -> new HashSet<>()).add(v);
                }
            }
        }
    }

    boolean checkRecursion() {
        Map<FnDecl, Integer> state = new HashMap<>();
        boolean found = false;
        for (FnDecl f : ck.fns.values()) {
            List<FnDecl> cycle = findCycle(f, state, new ArrayList<>(), true);
            if (cycle != null) {
                found = true;
                ck.diags.error(Code.E0401, cycle.get(0).nameSpan,
                    "recursion is not allowed: " + String.join(" -> ", cycle.stream().map(c -> c.name).toList()) + throughValue(cycle),
                    "rewrite with a loop; keep pending work in a fixed-capacity list (a stack) if needed");
            }
        }
        return found;
    }

    /**
     * Recursion through a function passed as a value, which the functions as written do not show: g passes itself to
     * apply, whose instance for g calls g. Checked on the functions that run: the plain ones and the instances.
     */
    boolean checkInstanceRecursion() {
        Map<FnDecl, Integer> state = new HashMap<>();
        List<FnDecl> nodes = new ArrayList<>();
        for (FnDecl f : ck.fns.values()) {
            if (f.generic()) nodes.addAll(f.instances.values());
            else nodes.add(f);
        }
        for (FnDecl f : nodes) {
            List<FnDecl> cycle = findCycle(f, state, new ArrayList<>(), false);
            if (cycle != null) {
                FnDecl first = cycle.get(0).origin != null ? cycle.get(0).origin : cycle.get(0);
                ck.diags.error(Code.E0401, first.nameSpan,
                    "recursion is not allowed: " + String.join(" -> ", cycle.stream().map(c -> c.name).toList())
                        + ", through a function passed as a value",
                    "rewrite with a loop; keep pending work in a fixed-capacity list (a stack) if needed");
                return true;
            }
        }
        return false;
    }

    /**
     * DFS that returns a cycle (first element repeated at the end) or null. {@code asWritten}: an instance stands
     * for the function it copies, as recursion is a property of the functions as written.
     */
    List<FnDecl> findCycle(FnDecl f, Map<FnDecl, Integer> state, List<FnDecl> path, boolean asWritten) {
        Integer st = state.get(f);
        if (st != null && st == 2) return null;
        if (st != null && st == 1) {
            List<FnDecl> cycle = new ArrayList<>(path.subList(path.indexOf(f), path.size()));
            cycle.add(f);
            return cycle;
        }
        state.put(f, 1);
        path.add(f);
        for (FnDecl callee : f.callees) {
            FnDecl c = asWritten && callee.origin != null ? callee.origin : callee;
            List<FnDecl> cycle = findCycle(c, state, path, asWritten);
            if (cycle != null) {
                // Mark the rest as done so the same cycle is reported once.
                for (FnDecl p : path) state.put(p, 2);
                return cycle;
            }
        }
        path.remove(path.size() - 1);
        state.put(f, 2);
        return null;
    }
}
