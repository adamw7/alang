package alang.check;

import alang.ast.Ast.*;
import alang.diag.Code;
import alang.diag.Span;
import alang.types.Type;
import java.util.*;

/**
 * Closures, `fn(x: i64) -> bool => x > limit` (SPEC §5): a function written where it is used, which may read the
 * variables around it. Each variable it reads becomes a read-only local of its own, a capture, which holds a copy of the
 * variable made each time the closure is evaluated. A closure is checked where it is written, in a context of its own
 * whose {@link Checker.Ctx#outer} is the one around it.
 *
 * <p>A closure that reads no variable is a function like any other, and a value. One that reads some is passed to a
 * function's parameter of a function type, whose instance calls it, or to a builtin such as sort_by, and is never stored:
 * so it is called only while the variables it copied are those of a call still running, and needs no memory but theirs.
 */
final class Closures {
    private final Checker ck;
    /** The closures the program runs, in the order they were checked: those not in a function as written. */
    final List<FnDecl> made = new ArrayList<>();
    /** The diagnostics each closure was last checked with: one checked quietly is checked again where it counts. */
    private final Map<FnDecl, Object> checkedWith = new HashMap<>();

    Closures(Checker ck) {
        this.ck = ck;
    }

    /** A closure used as a value: its function, if it reads no variable around it. */
    Type value(Lambda l) {
        Type.FnT t = check(l);
        if (t == null) return Type.ERROR;
        if (!storable(l.fn, l.span, "this closure")) return Type.ERROR;
        ck.functions.escape(l.fn);
        return t;
    }

    /**
     * Whether the closure {@code f} (or any function) may be a value: stored, returned or passed on to a parameter
     * whose type is an alias of a function type. E0201 for a closure that reads variables around it.
     */
    boolean storable(FnDecl f, Span at, String what) {
        if (f == null || f.closure == null || f.captures.isEmpty() && f.boundCaptures.isEmpty()) return true;
        LocalVar first = !f.captures.isEmpty() ? f.captures.keySet().iterator().next() : f.boundCaptures.keySet().iterator().next();
        ck.diags.error(Code.E0201, at, what + " reads `" + first.name + "`, a variable around it, so it cannot be a value: "
                + "stored, returned, or passed to a parameter whose type is an alias",
            "pass it straight to a parameter written as a function type, as in fn apply(f: fn(i64) -> i64, x: i64), or to a "
                + "builtin such as sort_by or count_if; or have it read only its parameters, and declare it as a function");
        return false;
    }

    /**
     * Checks the closure where it is written, once: its parameters, its result and its body, in a context of its own.
     * Returns its type, or null after reporting an error in its parameters or result.
     */
    Type.FnT check(Lambda l) {
        FnDecl f = l.fn;
        if (checkedWith.get(f) == ck.diags) {
            return f.paramVars.stream().anyMatch(v -> Type.isError(v.type)) || Type.isError(f.ret) ? null : f.fnType();
        }
        if (checkedWith.containsKey(f)) {
            // Checked before, quietly, as an argument's type is worked out once before it is checked: again, for real.
            f.locals.clear();
            f.paramVars.clear();
            f.defaults.clear();
            f.captures.clear();
            f.boundCaptures.clear();
            f.callees.clear();
            f.fnValues.clear();
            f.dynamicCalls.clear();
        }
        checkedWith.put(f, ck.diags);
        ck.signed.add(f);
        Checker.Ctx outer = ck.ctx;
        f.scope = outer.scope;
        boolean ok = true;
        Set<String> names = new HashSet<>();
        for (Param p : f.params) {
            Type t = ck.resolveType(p.typeRef());
            if (p.mut()) {
                ck.diags.error(Code.E0217, p.span(), "a closure's parameters cannot be `mut`",
                    "return the new value instead; a closure that changes a list in place is a function: fn f(xs: mut list[T; _])");
                t = Type.ERROR;
            }
            if (p.untrusted()) {
                ck.diags.error(Code.E0603, p.untrustedSpan(), "only a host fn's parameter can be marked `untrusted`", "remove `untrusted`");
            }
            if (p.def() != null) {
                ck.diags.error(Code.E0204, p.def().span, "a closure's parameters have no default values",
                    "remove `= " + ck.exprText(p.def()) + "`: whoever calls the closure passes every argument");
            }
            if (!names.add(p.name())) {
                ck.diags.error(Code.E0105, p.span(), "duplicate parameter `" + p.name() + "`");
            } else {
                LocalVar prev = Checker.visibleIn(outer, p.name());
                if (prev != null) {
                    ck.diags.error(Code.E0105, p.span(), "`" + p.name() + "` is already defined at line " + prev.span.line(),
                        "ALang has no shadowing; choose a new name such as " + p.name() + "2 or a more descriptive one");
                }
                ck.checkNameFree(p.name(), p.span());
            }
            ok &= !Type.isError(t);
            LocalVar v = new LocalVar(p.name(), p.span(), t, false, false, f.locals.size());
            f.locals.add(v);
            f.paramVars.add(v);
            f.defaults.add(null);
        }
        f.ret = f.retRef == null ? Type.VOID : ck.resolveType(f.retRef);
        ok &= !Type.isError(f.ret);
        Checker.Ctx inner = new Checker.Ctx();
        inner.scope = outer.scope;
        inner.file = outer.file;
        inner.routine = f;
        inner.fn = f;
        inner.typeParams = outer.typeParams;
        inner.outer = outer;
        Map<String, LocalVar> params = new HashMap<>();
        for (LocalVar v : f.paramVars) params.putIfAbsent(v.name, v);
        inner.scopes.push(params);
        ck.ctx = inner;
        try {
            boolean jumps = ck.statements.block(f.body);
            if (!jumps && !(f.ret instanceof Type.Void) && !Type.isError(f.ret)) {
                ck.diags.error(Code.E0301, l.span, "this closure does not return a value on every path",
                    "end it with `return <" + f.ret + ">;`, or give it an expression: fn(x: i64) -> " + f.ret + " => ...");
            }
        } finally {
            ck.ctx = outer;
        }
        if (!ck.asWritten() && !made.contains(f)) made.add(f);
        return ok ? f.fnType() : null;
    }

    /**
     * The variable {@code name} names around the closure being checked, as a capture of its own: a read-only local
     * that holds a copy of it. Null if it names none.
     */
    LocalVar capture(String name) {
        Checker.Ctx inner = ck.ctx;
        LocalVar outer;
        ck.ctx = inner.outer;
        try {
            outer = ck.lookupLocal(name);
        } finally {
            ck.ctx = inner;
        }
        if (outer == null) return null;
        FnDecl f = inner.fn;
        LocalVar c = new LocalVar(name, outer.span, outer.type, false, false, f.locals.size());
        f.locals.add(c);
        inner.scopes.peekLast().put(name, c);
        if (Checker.boundIn(inner.outer, outer) != null) f.boundCaptures.put(c, outer);
        else f.captures.put(c, outer);
        // `for x in mut xs` lends xs to x: the loop's body, closures in it included, cannot read xs otherwise.
        For lent = inner.outer.lent.get(outer);
        if (lent != null) inner.lent.put(c, lent);
        ck.captured.add(c);
        return c;
    }
}
