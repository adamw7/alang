package alang.check;

import alang.ast.*;
import alang.ast.Ast.*;
import alang.diag.*;
import alang.interp.*;
import alang.types.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * The checks of statements and of {@code match}: declarations, assignment and destructuring, loops and their
 * limits and labels, return, and match patterns with their exhaustiveness. Part of the {@link Checker}, which calls
 * {@link #block} for the body of every function and test, and which this calls back for expressions, types, scopes
 * and diagnostics.
 */
final class Statements {
    private final Checker ck;

    Statements(Checker ck) {
        this.ck = ck;
    }

    /** Checks a block in a new scope; returns true if it never completes normally. */
    boolean block(Block b) {
        ck.ctx.scopes.push(new HashMap<>());
        boolean jumps = stmts(b.stmts());
        ck.ctx.scopes.pop();
        return jumps;
    }

    boolean stmts(List<Stmt> list) {
        boolean jumps = false;
        boolean warned = false;
        for (Stmt s : list) {
            if (jumps && !warned) {
                ck.diags.warning(Code.W0301, s.span, "unreachable statement", "remove it, or move it before the return/break");
                warned = true;
            }
            if (stmt(s)) jumps = true;
        }
        return jumps;
    }

    boolean stmt(Stmt s) {
        Stmt outer = ck.ctx.stmt;
        ck.ctx.stmt = s;
        try {
            return checkStmt(s);
        } finally {
            ck.ctx.stmt = outer;
        }
    }

    boolean checkStmt(Stmt s) {
        return switch (s) {
            case Let l -> {
                ck.ctx.mutCallAllowed = l.init;
                ck.ctx.stored = l.init;
                Type t;
                if (l.typeRef == null) {
                    t = ck.missingType(l.mutable, l.name, l.nameSpan, l.init);
                } else {
                    t = ck.resolveType(l.typeRef);
                    Type it = ck.expr(l.init, t);
                    ck.requireAssignable(l.init, it, t);
                }
                ck.ctx.mutCallAllowed = null;
                ck.ctx.stored = null;
                l.var = ck.declare(l.name, l.nameSpan, t, l.mutable);
                ck.letInits.put(l.var, l.init);
                yield false;
            }
            case Assign a -> {
                assign(a);
                yield false;
            }
            case Destructure d -> {
                destructure(d);
                yield false;
            }
            case If i -> {
                boolean all = i.elseBlock != null;
                for (int k = 0; k < i.conds.size(); k++) {
                    condition(i.conds.get(k), "if");
                    if (!block(i.blocks.get(k))) all = false;
                }
                yield (i.elseBlock == null || block(i.elseBlock)) && all;
            }
            case While w -> {
                Type lt = ck.expr(w.limit, Type.I64);
                if (!Type.isInt(lt) && !Type.isError(lt)) {
                    ck.diags.error(Code.E0201, w.limit.span, "loop limit must be an integer, found " + lt);
                } else if (Checker.wide(lt)) {
                    ck.notWide(w.limit.span, "a loop limit", lt);
                }
                if (w.pattern == null) {
                    condition(w.cond, "while");
                    loop(w, w.body);
                    yield false;
                }
                // while let P = e: e is matched before each iteration, and the body sees the names P binds. A call
                // with `mut` arguments may be the whole of e, as of the right-hand side of a let: next(mut it).
                ck.ctx.mutCallAllowed = w.cond;
                Type t = matchSubject(w.cond, List.of(w.pattern));
                ck.ctx.mutCallAllowed = null;
                ck.ctx.scopes.push(new HashMap<>());
                pattern(w.pattern, t, this::matchBinding);
                if (w.guard != null) condition(w.guard, "while let");
                loop(w, w.body);
                ck.ctx.scopes.pop();
                yield false;
            }
            case For f -> {
                forLoop(f);
                yield false;
            }
            case Match m -> match(m);
            case Break b -> {
                if (ck.ctx.loopDepth == 0) {
                    ck.diags.error(Code.E0302, b.span, "`break` outside of a loop");
                    if (b.value != null) ck.expr(b.value, null);
                    yield true;
                }
                Loop valued = null;
                for (Loop l : ck.ctx.loops) {
                    if (l.valueType != null) {
                        valued = l;
                        break;
                    }
                }
                if (b.label != null && valued != null && b.value == null && ck.ctx.loops.stream().noneMatch(l -> b.label.equals(l.label))) {
                    // break x; inside a loop that gives a value, where no loop is labelled x: the value x.
                    b.value = new Name(b.labelSpan, b.label);
                    b.label = null;
                }
                if (b.label != null) b.target = labelled(b.label, "break", b.span);
                Loop to = b.label != null ? b.target : b.value != null ? valued : ck.ctx.loops.peek();
                if (b.value != null) {
                    // break v: leaves the innermost loop that gives a value, with v; a call with `mut` arguments may be
                    // all of v.
                    Type want = to == null ? null : to.valueType;
                    if (to == null) {
                        ck.diags.error(Code.E0311, b.span, "`break` with a value leaves a loop that gives a value, and no loop around it gives one",
                            "write break; to leave the loop; a loop gives a value as the whole value of a let, var, assignment "
                                + "or return: let i: i64 = for i, x in xs { if x == 0 { break i; } } else -1;");
                    }
                    ck.ctx.mutCallAllowed = b.value;
                    Type vt = ck.expr(b.value, want);
                    ck.ctx.mutCallAllowed = null;
                    if (want != null) ck.requireAssignable(b.value, vt, want);
                    b.target = to;
                } else if (to != null && to.valueType != null) {
                    ck.diags.error(Code.E0311, b.span, "this loop gives a value: leave it with `break value;`",
                        "the value after `else` is the loop's when it ends without a break; break " + exampleValue(to.valueType)
                            + "; leaves it with another");
                }
                yield true;
            }
            case Continue c -> {
                if (ck.ctx.loopDepth == 0) ck.diags.error(Code.E0302, c.span, "`continue` outside of a loop");
                else if (c.label != null) c.target = labelled(c.label, "continue", c.span);
                yield true;
            }
            case Return r -> {
                returnStmt(r);
                yield true;
            }
            case Assert a -> {
                condition(a.cond, "assert");
                yield false;
            }
            case ExprStmt e -> exprStmt(e);
        };
    }

    void loop(Loop l, Block body) {
        if (l.label != null) {
            for (Loop outer : ck.ctx.loops) {
                if (l.label.equals(outer.label)) {
                    ck.diags.error(Code.E0105, l.labelSpan, "label `" + l.label + "` is already used by a loop around this one",
                        "give each nested loop its own label");
                    break;
                }
            }
        }
        ck.ctx.loopDepth++;
        ck.ctx.loops.push(l);
        block(body);
        ck.ctx.loops.pop();
        ck.ctx.loopDepth--;
    }

    /** A value of type t to show in a hint, as text. */
    static String exampleValue(Type t) {
        if (Type.isBool(t)) return "true";
        if (Type.isFloat(t)) return "0.0";
        if (Type.isInt(t)) return "0";
        if (t instanceof Type.Str) return "\"\"";
        return "value";
    }

    /**
     * `for ... { ... break v; ... } else e`: a loop that gives a value, only as the whole value of a let, var,
     * assignment or return, whose type it takes: each `break v;` that leaves it and e must have that type.
     */
    Type loopExpr(LoopExpr l, Type expected) {
        if (ck.ctx.mutCallAllowed != l) {
            ck.diags.error(Code.E0311, l.span, "a loop gives a value only as the whole value of a let, var, assignment or return",
                "give it a variable of its own: let found: " + (expected == null ? "T" : expected) + " = for ... { ... } else ...; "
                    + "and use that");
        }
        ck.ctx.mutCallAllowed = null;
        Type t = expected;
        if (t == null || Type.isError(t)) {
            // Without a declared type, the else value says what the loop gives.
            t = ck.expr(l.otherwise, null);
            l.loop.valueType = t;
            checkStmt(l.loop);
        } else {
            l.loop.valueType = t;
            checkStmt(l.loop);
            Type ot = ck.expr(l.otherwise, t);
            ck.requireAssignable(l.otherwise, ot, t);
        }
        return t;
    }

    /** The loop around this statement labelled {@code label}, or null after reporting that there is none. */
    Loop labelled(String label, String jump, Span at) {
        List<String> labels = new ArrayList<>();
        for (Loop l : ck.ctx.loops) {
            if (label.equals(l.label)) return l;
            if (l.label != null) labels.add(l.label);
        }
        String close = labels.isEmpty() ? null : Checker.didYouMean(label, labels);
        String hint = labels.isEmpty()
            ? "label the loop to " + jump + ": " + label + ": for x in xs { ... " + jump + " " + label + "; }"
            : close != null ? close : "the loops around it are labelled " + String.join(", ", labels);
        ck.diags.error(Code.E0302, at, "`" + jump + " " + label + "` is not inside a loop labelled `" + label + "`", hint);
        return null;
    }

    void condition(Expr e, String what) {
        Type t = ck.expr(e, Type.BOOL);
        if (!Type.isBool(t) && !Type.isError(t)) {
            String hint = Type.isNumeric(t) ? "there is no truthiness; compare explicitly, e.g. x != 0" : null;
            ck.diags.error(Code.E0211, e.span, "condition of `" + what + "` must be bool, found " + t, hint);
        }
    }

    /**
     * `let (a, b): (T1, T2) = e;`, `let Point(x: px, y: _): Point = p;`: e is a value of that type, and the pattern takes
     * it apart into new variables; it must match every value of the type (E0306), as a let cannot fail.
     */
    void destructure(Destructure d) {
        Type t;
        ck.ctx.mutCallAllowed = d.init;
        if (d.loopItem) {
            t = ck.expr(d.init, null);
        } else if (d.typeRef == null) {
            t = ck.missingType(d.mutable, exprTextOf(d.pattern.span), d.pattern.span, d.init);
        } else {
            t = ck.resolveType(d.typeRef);
            Type it = ck.expr(d.init, t);
            ck.requireAssignable(d.init, it, t);
        }
        ck.ctx.mutCallAllowed = null;
        if (d.pattern instanceof TuplePat tp && !Type.isError(t)) {
            String problem = null;
            String hint = null;
            if (!(t instanceof Type.TupleT tt)) {
                if (d.loopItem) {
                    // `for (i, x) in xs`: the index and element of another language's enumerate.
                    problem = "for (...) takes each element apart as a tuple, but the elements are " + t;
                    hint = tp.elems.size() == 2
                        ? "for i, x in xs { } gives each element with its index, without parentheses"
                        : "name the element: for x in xs { }";
                } else {
                    problem = "let (...) takes a tuple apart, but " + t + " is not a tuple";
                    hint = "declare one variable: let x: " + t + " = ...;";
                }
            } else if (tt.elems().size() != tp.elems.size()) {
                problem = tp.elems.size() + " names for a tuple of " + tt.elems().size() + " elements";
                hint = "give one name per element, and _ for one you do not need";
            }
            if (problem != null) {
                ck.diags.error(Code.E0201, d.typeRef == null ? d.pattern.span : d.typeRef.span(), problem, hint);
                t = Type.ERROR;
            }
        }
        // The else block runs where the pattern did not match, before its names are declared.
        if (d.elseBlock != null && !block(d.elseBlock)) {
            ck.diags.error(Code.E0309, d.elseBlock.span(), "the else block of a let must leave: the names of the pattern "
                + "have no value after it", "end it with return, break, continue or panic(\"...\")");
        }
        boolean ok = pattern(d.pattern, t, (b, bt) -> ck.declare(b.name, b.span, bt, d.mutable));
        if (ok && !Type.isError(t)) {
            String missing = Coverage.missing(List.of(d.pattern), t);
            if (d.elseBlock != null) {
                if (missing == null) {
                    ck.diags.error(Code.E0307, d.pattern.span, "the pattern always matches, so the else block never runs",
                        "remove the else block" + (d.pattern instanceof BindPat ? ": let " + exprTextOf(d.pattern.span) + ": "
                            + t + " = ...;" : ""));
                }
            } else if (missing != null) {
                String what = missing.equals("_") ? "values other than the one it names" : missing;
                if (d.loopItem) {
                    ck.diags.error(Code.E0306, d.pattern.span, "the pattern of a for loop does not match every element, of type "
                        + t + ": missing " + what, "go through the elements with a name, for x in xs { }, and match x in the body");
                } else {
                    ck.diags.error(Code.E0306, d.pattern.span, "the pattern of a let does not match every value of " + t + ": missing "
                        + what, "add an else block that leaves: let " + exprTextOf(d.pattern.span) + ": " + t
                            + " = ... else { return ...; }; or use match, or if let " + exprTextOf(d.pattern.span) + " = ... { }");
                }
            }
        }
    }

    void assign(Assign a) {
        Name root = Checker.rootName(a.target);
        if (root == null) {
            ck.diags.error(Code.E0206, a.target.span, "cannot assign to this expression");
            return;
        }
        LocalVar v = ck.lookupLocal(root.name);
        if (v == null) {
            if (ck.consts.containsKey(root.name)) {
                ck.diags.error(Code.E0205, root.span, "cannot assign to constant `" + root.name + "`",
                    "copy it into a variable first: var x: T = " + root.name + ";");
            } else if (ck.typeExists(root.name)) {
                ck.diags.error(Code.E0206, root.span, "cannot assign to `" + root.name + "`, it is a type");
            } else {
                ck.unknownName(root);
            }
            ck.expr(a.value, null);
            return;
        }
        Type tt = ck.expr(a.target, null);
        if (!v.mutable) {
            ck.diags.error(Code.E0205, root.span, "cannot assign to `" + v.name + "`, it is immutable",
                immutableHint(v, a.target));
        }
        ck.ctx.mutCallAllowed = a.value;
        if (a.op == null) ck.ctx.stored = a.value;
        Type vt = ck.expr(a.value, tt);
        ck.ctx.mutCallAllowed = null;
        ck.ctx.stored = null;
        if (a.op == null) {
            if (!Type.assignable(vt, tt) && sameKindUnknownCapacity(tt, vt)) {
                // Into a parameter's `_` capacity: say how to copy the value into the very variable.
                String t = ck.exprText(a.target);
                String value = ck.exprText(a.value);
                ck.diags.error(Code.E0201, a.value.span, "type mismatch: expected " + tt + ", found " + vt,
                    tt instanceof Type.Str
                        ? "the capacity of " + tt + " is not known here, so only an empty str is sure to fit; to copy the "
                            + "text, clear it and append: clear(mut " + t + "); append(mut " + t + ", " + value + "); "
                            + "append traps (R0004) if it does not fit"
                        : "the capacity of " + tt + " is not known here, so only an empty list is sure to fit; to copy the "
                            + "elements, clear it and push each one: clear(mut " + t + "); for x in " + value + " { push(mut " + t
                            + ", x); } push traps (R0004) when the list is full");
                return;
            }
            ck.requireAssignable(a.value, vt, tt);
            return;
        }
        if (Type.isError(tt) || Type.isError(vt)) return;
        if (!Type.isNumeric(tt) || (a.op == BinOp.MOD && !Type.isInt(tt))) {
            ck.diags.error(Code.E0203, a.span, "operator `" + a.op.text + "=` is not defined for " + tt);
        } else if (!vt.equals(tt)) {
            ck.mismatch(a.value, vt, tt);
        }
    }

    /** Whether {@code to} is a str or list whose capacity is a parameter's `_`, and {@code from} one of the same kind. */
    static boolean sameKindUnknownCapacity(Type to, Type from) {
        if (to instanceof Type.Str s) return s.cap() < 0 && from instanceof Type.Str;
        return to instanceof Type.ListT l && l.cap() < 0 && from instanceof Type.ListT f && f.elem().equals(l.elem());
    }

    /** How to change {@code place}, whose root is the immutable {@code v}; the advice depends on what declared it. */
    String immutableHint(LocalVar v, Expr place) {
        if (ck.captured.contains(v)) {
            return "a closure reads a copy of `" + v.name + "`, made when it is evaluated, and cannot change it; have it return "
                + "what it computes, and change " + v.name + " outside it, or copy it: var " + v.name + "2: " + v.type + " = "
                + v.name + ";";
        }
        if (ck.ctx.fn != null && ck.ctx.fn.closure != null && ck.ctx.fn.paramVars.contains(v)) {
            return "a closure's parameters are read-only; copy it: var " + v.name + "2: " + v.type + " = " + v.name + ";";
        }
        if (ck.ctx.fn != null && ck.ctx.fn.paramVars.contains(v)) {
            String hint = "parameters are read-only; declare it as `" + v.name + ": mut " + v.type + "` (callers then pass `mut x`)";
            // A variable cannot have a `_` capacity, so a parameter with one cannot be copied as it is.
            return Type.hasAnyCapacity(v.type) ? hint : hint + ", or copy it: var " + v.name + "2: " + v.type + " = " + v.name + ";";
        }
        For loop = ck.loopVars.get(v);
        if (loop != null && v == loop.indexVar) {
            return "`" + v.name + "` is the index of each element, which the loop sets; to count something else, "
                + "declare a var before the loop: var count: i64 = 0;";
        }
        if (loop != null && loop.isRange()) {
            String from = ck.exprText(loop.from);
            String to = ck.exprText(loop.to);
            return "`" + v.name + "` steps through the range by itself; to move it yourself, use a while loop instead: var "
                + v.name + ": " + v.type + " = " + from + "; while " + v.name + " < " + to + " limit "
                + (from.equals("0") ? to : "<iterations>") + " { ... " + v.name + " += 1; }";
        }
        if (loop != null) {
            Name coll = Checker.rootName(loop.from);
            if (coll != null && ck.lookupLocal(coll.name) != null) {
                String items = ck.exprText(loop.from);
                String index = ck.freshName("i");
                String text = ck.exprText(place);
                String rest = text.startsWith(v.name) ? text.substring(v.name.length()) : "";
                return "`" + v.name + "` is a copy of each element; to change the elements of `" + items
                    + "`, loop over indexes and write `" + items + "[" + index + "]" + rest + "` instead of `"
                    + v.name + rest + "`: for " + index + " in 0..len(" + items + ") { }";
            }
        }
        if ((loop != null || ck.matchBindings.contains(v)) && Type.hasAnyCapacity(v.type)) {
            return "`" + v.name + "` is a read-only copy " + (loop != null ? "of each element" : "of the payload")
                + "; change the element in place through its index instead";
        }
        if (loop != null || ck.matchBindings.contains(v)) {
            String what = loop != null ? "of each element" : "of the payload";
            return "`" + v.name + "` is a read-only copy " + what + "; to change it, copy it into a variable: var "
                + ck.freshName(v.name) + ": " + v.type + " = " + v.name + ";";
        }
        Expr init = ck.letInits.get(v);
        if (init != null && init.isPlace() && Type.isAggregate(init.type) && !(place instanceof Name)) {
            // `let it: Item = items[0]; it.qty += 1;`: with `var`, the change would be made to the copy and lost.
            String from = ck.exprText(init);
            String text = ck.exprText(place);
            String rest = text.startsWith(v.name) ? text.substring(v.name.length()) : "";
            return "`" + v.name + "` is a copy of `" + from + "`; to change `" + from + "` itself, write `" + from + rest
                + "` instead of `" + text + "` (declaring `" + v.name + "` with `var` would change only the copy)";
        }
        return "declare it with `var` instead of `let`";
    }

    void forLoop(For f) {
        if (f.inPlace && f.isRange()) {
            ck.diags.error(Code.E0212, f.from.span, "a range has no elements to change: `mut` goes before an array, list, str or map",
                "write for i in " + ck.exprText(f.from) + (f.inclusive ? "..=" : "..") + ck.exprText(f.to) + " { }");
            f.inPlace = false;
        }
        Type varType = f.isRange() ? rangeVarType(f) : f.inPlace ? inPlaceVarType(f) : elementVarType(f);
        if (f.rev && f.pieces() != null) {
            ck.diags.error(Code.E0212, f.from.span, "rev goes through a range, array, list or str backwards, not the pieces of "
                    + f.pieces().name + ", which are made from the front",
                "store them in a list first: let parts: list[str[32]; 16] = " + ck.exprText(f.from) + "; for p in rev parts { }");
        }
        ck.ctx.scopes.push(new HashMap<>());
        if (f.indexName != null) {
            // For a map, `for k, v in m` gives each key with its value.
            Type indexType = f.from.type instanceof Type.MapT mt ? mt.key() : Type.I64;
            f.indexVar = ck.declare(f.indexName, f.indexSpan, indexType, false);
            ck.loopVars.put(f.indexVar, f);
        }
        Name lentRoot = f.inPlace ? Checker.rootName(f.from) : null;
        f.var = ck.declare(f.name, f.nameSpan, varType, f.inPlace, f.inPlace);
        if (!f.inPlace) ck.loopVars.put(f.var, f);
        if (lentRoot != null && lentRoot.local != null) ck.ctx.lent.put(lentRoot.local, f);
        loop(f, f.body);
        if (lentRoot != null && lentRoot.local != null) ck.ctx.lent.remove(lentRoot.local);
        ck.ctx.scopes.pop();
        if (!f.isRange() && !f.inPlace) {
            Expr src = f.source();
            Name root = src.isPlace() ? Checker.rootName(src) : null;
            f.snapshot = root != null && root.local != null && Uses.changes(f.body, root.local);
            if (src instanceof SliceExpr sl) {
                // A slice is read where it is, unless the body may change what it is part of.
                Name sliced = sl.target.isPlace() ? Checker.rootName(sl.target) : null;
                sl.view = sliced == null || sliced.local == null || !Uses.changes(f.body, sliced.local);
            }
        }
    }

    /** The type of the variable of {@code for x in a..b}: that of the bounds, which must be one integer type. */
    private Type rangeVarType(For f) {
        Type[] ts = ck.sameTypeOperands(f.from, f.to, null);
        Type varType = ts[0];
        if (!Type.isError(ts[0]) && !Type.isError(ts[1])) {
            if (!Type.isInt(ts[0]) || !Type.isInt(ts[1])) {
                ck.diags.error(Code.E0201, f.from.span, "range bounds must be integers, found " + ts[0] + " and " + ts[1]);
                varType = Type.ERROR;
            } else if (!ts[0].equals(ts[1])) {
                ck.diags.error(Code.E0201, f.to.span, "range bounds have different types: " + ts[0] + " and " + ts[1],
                    "convert one bound, e.g. 0..i64(n)");
                varType = Type.ERROR;
            } else if (Checker.wide(ts[0])) {
                ck.notWide(f.from.span, "a range", ts[0]);
                varType = Type.ERROR;
            }
        }
        if (f.step != null) rangeStep(f, varType);
        if (f.indexName != null) {
            ck.diags.error(Code.E0212, f.indexSpan, "a range has no index: its values are the indexes",
                "write for " + f.name + " in " + ck.exprText(f.from) + (f.inclusive ? "..=" : "..") + ck.exprText(f.to) + " { }");
        }
        return varType;
    }

    /** Checks the step of {@code for x in a..b step k}: a positive {@code varType}. */
    private void rangeStep(For f, Type varType) {
        Type st = ck.expr(f.step, Type.isError(varType) ? Type.I64 : varType);
        if (!Type.isError(st) && !Type.isError(varType) && !st.equals(varType)) {
            ck.diags.error(Code.E0201, f.step.span, "the step of a range of " + varType + " must be " + varType + ", found " + st,
                "convert it: step " + varType + "(" + ck.exprText(f.step) + ")");
        } else if (f.step instanceof IntLit lit && lit.value.signum() <= 0) {
            String hint;
            if (lit.value.equals(java.math.BigInteger.ONE.negate()) && f.from instanceof IntLit a && f.to instanceof IntLit b) {
                // `10..0 step -1` counts 10 down to 1: the same values as rev 1..=10.
                java.math.BigInteger low = f.inclusive ? b.value : b.value.add(java.math.BigInteger.ONE);
                hint = "to count down from " + a.value + " to " + low + ", go through the range backwards: for " + f.name
                    + " in rev " + low + "..=" + a.value + " { }";
            } else {
                hint = "to count down, go through the range backwards: `for i in rev a..b step k` takes the values "
                    + "of a..b step k, the last one first";
            }
            ck.diags.error(Code.E0202, f.step.span, "a range's step must be positive, found " + lit.value, hint);
        }
    }

    /** The type of the variable of {@code for x in mut xs}: an element of the array, list or str, or a value of the map. */
    private Type inPlaceVarType(For f) {
        Type ct = ck.mutPlace(f.from);
        if (Checker.rootName(f.from) == null && !Type.isError(ct = f.from.type)) {
            ck.diags.error(Code.E0206, f.from.span, "`for x in mut` changes the elements of a variable, and `"
                    + ck.exprText(f.from) + "` is not one",
                "copy it into a variable first: var xs: " + ct + " = " + ck.exprText(f.from) + ";");
            ct = Type.ERROR;
        }
        Type varType = Type.elementOf(ct);
        if (ct instanceof Type.MapT mt) {
            varType = mt.value();
            if (f.indexName == null) {
                ck.diags.error(Code.E0212, f.from.span, "the keys of a map stay as they are; `for k, v in mut m` changes each value v",
                    "write for k, v in mut " + ck.exprText(f.from) + " { }");
            }
        }
        if (varType == null) {
            ck.unlessError(ct, Code.E0212, f.from.span, "`for x in mut` changes the elements of an array, list or str, or the values "
                    + "of a map, found " + ct,
                ct instanceof Type.SetT ? "the values of a set are kept in order; remove one and insert another" : null);
            varType = Type.ERROR;
        }
        if (f.name.startsWith("$")) {
            ck.diags.error(Code.E0212, f.nameSpan, "`for P in mut xs` takes no pattern: a pattern takes copies apart",
                "name the element and change its parts: for x in mut " + ck.exprText(f.from) + " { x.0 += 1; }");
        }
        return varType;
    }

    /** The type of the variable of {@code for x in xs}: an element of what it goes through, or a key of a map. */
    private Type elementVarType(For f) {
        // split and words in a for loop make one piece at a time: there is no list for them to take a type from.
        Builtin b = f.from instanceof Call c ? Builtin.byName(c.name) : null;
        if (b == Builtin.SPLIT || b == Builtin.WORDS || b == Builtin.CHARS || b == Builtin.WINDOWS || b == Builtin.CHUNKS) {
            ck.ctx.pieces = (Call) f.from;
        }
        Type ct = ck.expr(f.from, null);
        ck.ctx.pieces = null;
        Type varType = Type.elementOf(ct);
        if (ct instanceof Type.SetT st) varType = st.elem();
        if (ct instanceof Type.MapT mt) varType = f.indexName != null ? mt.value() : mt.key();
        if (varType == null) {
            ck.unlessError(ct, Code.E0212, f.from.span, "cannot iterate over " + ct,
                Type.isInt(ct) ? "to count, use a range: for i in 0..n { }" : "iterate over an array, list or str");
            varType = Type.ERROR;
        }
        return varType;
    }

    void returnStmt(Return r) {
        if (ck.ctx.fn == null) {
            if (r.value != null) {
                ck.diags.error(Code.E0303, r.span, "tests cannot return a value");
                ck.expr(r.value, null);
            }
            return;
        }
        Type ret = ck.ctx.fn.ret;
        if (r.value == null) {
            ck.require(ret instanceof Type.Void, ret, Code.E0303, r.span,
                "function `" + ck.ctx.fn.name + "` must return a value of type " + ret);
            return;
        }
        if (ret instanceof Type.Void) {
            ck.diags.error(Code.E0303, r.value.span, "function `" + ck.ctx.fn.name + "` has no return type but returns a value",
                "add a return type: fn " + ck.ctx.fn.name + "(...) -> T");
            ck.expr(r.value, null);
            return;
        }
        ck.ctx.mutCallAllowed = r.value;
        ck.ctx.stored = r.value;
        Type t = ck.expr(r.value, ret);
        ck.ctx.mutCallAllowed = null;
        ck.ctx.stored = null;
        ck.requireAssignable(r.value, t, ret);
    }

    /** W0302 for a call, written {@code text}, whose result of type t a statement drops; {@code store} is what to store. */
    void unusedResult(Expr call, Type t, String text, String store) {
        // In a test that expects a trap, a call is often there only to trap.
        boolean trapTest = ck.ctx.routine instanceof TestDecl td && td.expectedTrap != null;
        if (!(t instanceof Type.Void) && !Type.isError(t) && !trapTest) {
            ck.diags.warning(Code.W0302, call.span, "the result of `" + text + "` (" + t + ") is not used",
                "store it: let value: " + t + " = " + store + ";");
        }
    }

    boolean exprStmt(ExprStmt s) {
        Expr e = s.expr;
        if (e instanceof Call c) {
            ck.ctx.mutCallAllowed = c;
            Type t = ck.expr(c, null);
            ck.ctx.mutCallAllowed = null;
            if (c.builtin == Builtin.PANIC) return true;
            if (c.builtin != Builtin.POP && c.builtin != Builtin.REMOVE) unusedResult(c, t, c.name, c.name + "(...)");
            return false;
        }
        if (e instanceof CallValue cv) {
            unusedResult(cv, ck.expr(cv, null), ck.exprText(cv), ck.exprText(cv));
            return false;
        }
        if (e instanceof VariantCall vc) {
            // ns.f(...) is a call of a function of an imported file.
            ck.ctx.mutCallAllowed = vc;
            Type t = ck.expr(vc, null);
            ck.ctx.mutCallAllowed = null;
            if (vc.asCall != null || vc.asValueCall != null) {
                unusedResult(vc, t, ck.exprText(vc), ck.exprText(vc));
                return false;
            }
            if (Type.isError(t)) return false;
            ck.diags.error(Code.E0305, e.span, "this expression has no effect", "only function calls can be used as statements");
            return false;
        }
        if (e instanceof Try tr && (tr.inner instanceof Call || tr.inner instanceof VariantCall)) {
            // `check(x)?;`: the call is made for its failure, which `?` returns; its value is not needed.
            ck.ctx.mutCallAllowed = tr;
            ck.expr(tr, null);
            ck.ctx.mutCallAllowed = null;
            return false;
        }
        Type t = ck.expr(e, null);
        // `xs.push(1);` and `show(n: 1);` are calls written the wrong way. Their own error already says how
        // to write them, and "only function calls can be used as statements" would mislead.
        if ((e instanceof VariantCall || e instanceof StructLit) && Type.isError(t)) return false;
        String hint = "only function calls can be used as statements";
        if (e instanceof Binary b && b.op == BinOp.EQ) hint = "did you mean assignment `=` instead of `==`?";
        else if (e instanceof Binary b && b.op.isArith()) hint = "did you mean a compound assignment like x " + b.op.text + "= ...?";
        ck.diags.error(Code.E0305, e.span, "this expression has no effect", hint);
        return false;
    }

    boolean match(Match m) {
        Type t = matchSubject(m.subject, m.arms.stream().map(Arm::pattern).toList());
        boolean allJump = true;
        boolean ok = true;
        for (Arm arm : m.arms) {
            ck.ctx.scopes.push(new HashMap<>());
            ok &= pattern(arm.pattern(), t, this::matchBinding);
            if (arm.guard() != null) condition(arm.guard(), "if");
            if (!block(arm.body())) allJump = false;
            ck.ctx.scopes.pop();
        }
        if (ok && !Type.isError(t)) {
            coverage(m.arms.stream().map(Arm::pattern).toList(), m.arms.stream().map(a -> a.guard() != null).toList(), t,
                m.span, m.ifLet);
        }
        return allJump && !m.arms.isEmpty();
    }

    /** `match e { P => a, ... }` as an expression: the type of its arms' values, which share one, as an if expression's do. */
    Type matchExpr(MatchExpr m, Type expected) {
        Type t = matchSubject(m.subject, m.arms.stream().map(ExprArm::pattern).toList());
        Expr outer = ck.ctx.stored;
        boolean ok = true;
        Type result = null;
        List<Type> types = new ArrayList<>();
        for (ExprArm arm : m.arms) {
            ck.ctx.scopes.push(new HashMap<>());
            ok &= pattern(arm.pattern(), t, this::matchBinding);
            if (arm.guard() != null) condition(arm.guard(), "if");
            ck.ctx.stored = outer == m && Checker.typedByTarget(arm.value()) ? arm.value() : null;
            Type vt = ck.expr(arm.value(), expected != null ? expected : result);
            ck.ctx.stored = outer;
            ck.ctx.scopes.pop();
            if (vt instanceof Type.Void) {
                return ck.error(Code.E0201, arm.value().span, "an arm of a match expression returns nothing",
                    "use a match statement: match e { P => { f(); } ... }");
            }
            if (Type.isError(vt)) ok = false;
            types.add(vt);
            if (!Type.isError(vt)) result = result == null ? vt : Checker.widen(result, vt);
        }
        if (ok && !Type.isError(t)) {
            coverage(m.arms.stream().map(ExprArm::pattern).toList(), m.arms.stream().map(a -> a.guard() != null).toList(), t,
                m.span, false);
        }
        if (!ok || result == null) return Type.ERROR;
        for (int i = 0; i < types.size(); i++) {
            if (!Type.assignable(types.get(i), result)) {
                return ck.error(Code.E0201, m.arms.get(i).value().span, "the arms of a match expression have different types: "
                    + types.get(0) + " and " + types.get(i), Type.isNumeric(types.get(0)) && Type.isNumeric(types.get(i))
                        ? "convert one: " + types.get(0) + "(" + ck.exprText(m.arms.get(i).value()) + ")" : "give every arm the same type");
            }
        }
        return result;
    }

    /** The subject of a match, checked: the type its patterns match, or ERROR after reporting one they cannot. */
    Type matchSubject(Expr subject, List<Pattern> patterns) {
        Type t = ck.expr(subject, null);
        // A str is read where it is unless an arm binds it to a name, which takes a copy.
        if (t instanceof Type.Str && patterns.stream().allMatch(p -> Ast.allBindings(p).isEmpty())) Checker.readInPlace(subject);
        boolean supported = Type.isError(t) || t instanceof Type.EnumT || Type.isInt(t) || Type.isBool(t)
            || t instanceof Type.Str || t instanceof Type.TupleT || t instanceof Type.StructT || t instanceof Type.ListT
            || t instanceof Type.ArrayT;
        if (!supported) {
            return ck.error(Code.E0308, subject.span, "cannot match on a value of type " + t,
                "match works on enums, integers, bool, str, tuples, structs, arrays and lists; use if/else for other types");
        }
        return t;
    }

    /** A name in a match arm's pattern: a new, read-only variable. */
    LocalVar matchBinding(BindPat b, Type t) {
        LocalVar v = ck.declare(b.name, b.span, t, false);
        ck.matchBindings.add(v);
        return v;
    }

    /**
     * Checks a pattern against a value of type {@code t}, and declares its names with {@code binder}. Returns false
     * after reporting an error (or when t already is one), so that coverage is not checked on top of it.
     */
    boolean pattern(Pattern p, Type t, Checker.Binder binder) {
        if (Type.isError(t)) {
            for (BindPat b : Ast.bindings(p)) b.var = binder.bind(b, Type.ERROR);
            return false;
        }
        return switch (p) {
            case WildPat w -> true;
            case BindPat b -> {
                b.var = binder.bind(b, t);
                yield true;
            }
            case IntPat i -> {
                if (!Type.isInt(t)) yield mismatchedPattern(p, "integer pattern", t);
                if (i.codePoint && Type.kind(t).bits == 8) {
                    ck.codePointNotByte(p.span, i.value, t);
                    yield false;
                }
                if (!Type.kind(t).fits(i.value)) {
                    ck.diags.error(Code.E0202, p.span, "pattern " + i.value + " is out of range for " + t);
                    yield false;
                }
                yield true;
            }
            case RangePat r -> {
                if (!Type.isInt(t)) yield mismatchedPattern(p, "range pattern", t);
                if (r.codePoint && Type.kind(t).bits == 8) {
                    ck.codePointNotByte(p.span, r.hi, t);
                    yield false;
                }
                for (java.math.BigInteger bound : List.of(r.lo, r.inclusive ? r.hi : r.hi.add(java.math.BigInteger.ONE))) {
                    if (!Type.kind(t).fits(bound) && !(!r.inclusive && bound.equals(Type.kind(t).max().add(java.math.BigInteger.ONE)))) {
                        ck.diags.error(Code.E0202, p.span, "bound " + bound + " of the range is out of range for " + t,
                            t + " holds " + Type.kind(t).min() + ".." + Type.kind(t).max());
                        yield false;
                    }
                }
                if (r.lo.compareTo(r.hi) > 0) {
                    ck.diags.error(Code.E0308, p.span, "range pattern " + exprTextOf(p.span) + " matches no value",
                        "write the smaller bound first, and use ..= to include the second: 1..=5");
                    yield false;
                }
                r.kind = Type.kind(t);
                yield true;
            }
            case StrPat sp -> t instanceof Type.Str || mismatchedPattern(p, "string pattern", t);
            case BoolPat b -> Type.isBool(t) || mismatchedPattern(p, "bool pattern", t);
            case VariantPat v -> variantPattern(v, t, binder);
            case TuplePat tp -> {
                if (!(t instanceof Type.TupleT tt)) yield mismatchedPattern(p, "tuple pattern", t);
                if (tt.elems().size() != tp.elems.size()) {
                    ck.diags.error(Code.E0308, p.span, "a pattern of " + tp.elems.size() + " elements cannot match a tuple of "
                        + tt.elems().size(), "write one pattern per element, and _ for one you do not need");
                    for (BindPat b : Ast.bindings(p)) b.var = binder.bind(b, Type.ERROR);
                    yield false;
                }
                boolean ok = true;
                for (int i = 0; i < tp.elems.size(); i++) ok &= pattern(tp.elems.get(i), tt.elems().get(i), binder);
                yield ok;
            }
            case StructPat sp -> structPattern(sp, t, binder);
            case OrPat o -> orPattern(o, t, binder);
            case ListPat lp -> {
                Type elem = Type.elementOf(t);
                if (elem == null) {
                    for (BindPat b : Ast.bindings(p)) b.var = binder.bind(b, Type.ERROR);
                    yield mismatchedPattern(p, "list pattern", t);
                }
                // The most elements a value of t has: an array has exactly its length.
                int most = t instanceof Type.ArrayT a ? a.len() : Type.capacity(t);
                boolean ok = true;
                if (lp.named() > most || t instanceof Type.ArrayT && !lp.rest && lp.named() != most) {
                    ck.diags.error(Code.E0308, p.span, "a pattern of " + (lp.rest ? "at least " : "") + lp.named() + " element(s) cannot match "
                            + (t instanceof Type.ArrayT ? "an array of " + most : "a value of " + t + ", which holds at most " + most),
                        t instanceof Type.ArrayT ? "write one pattern per element, or `..` for the ones you do not need" : null);
                    ok = false;
                }
                for (Pattern e : lp.prefix) ok &= pattern(e, elem, binder);
                for (Pattern e : lp.suffix) ok &= pattern(e, elem, binder);
                yield ok;
            }
        };
    }

    /** E0308 for a pattern of the wrong kind; its names are declared all the same, so their uses are no errors. */
    boolean mismatchedPattern(Pattern p, String what, Type t) {
        ck.diags.error(Code.E0308, p.span, what + " cannot match a value of type " + t);
        return false;
    }

    String exprTextOf(Span s) {
        return (s.file() == null ? ck.diags.source() : s.file()).text(s);
    }

    boolean variantPattern(VariantPat v, Type t, Checker.Binder binder) {
        if (!(t instanceof Type.EnumT et)) {
            for (BindPat b : Ast.bindings(v)) b.var = binder.bind(b, Type.ERROR);
            return mismatchedPattern(v, "enum pattern", t);
        }
        EnumDecl d = et.decl();
        EnumDecl named = v.qualifier == null ? ck.enums.get(v.enumName)
            : ck.aliasScope(v.qualifier) == null ? null : ck.enums.in(ck.aliasScope(v.qualifier), v.enumName);
        ck.visible(named, v.span);
        Variant variant = v.enumName.equals(d.name) && (named == null || named == Ast.origin(d)) ? d.variant(v.variantName) : null;
        if (!v.enumName.equals(d.name) || named != null && named != Ast.origin(d)) {
            ck.diags.error(Code.E0308, v.span, "pattern of enum `" + v.enumName + "` cannot match a value of type " + d.name,
                "write " + d.name + "." + v.variantName);
        } else if (variant == null) {
            ck.diags.error(Code.E0107, v.span, "enum `" + d.name + "` has no variant `" + v.variantName + "`",
                Checker.didYouMean(v.variantName, variantNames(d)));
        }
        if (variant == null) {
            for (BindPat b : Ast.bindings(v)) b.var = binder.bind(b, Type.ERROR);
            return false;
        }
        v.variant = variant;
        int n = variant.payload.size();
        if (n == 0 && v.args != null) {
            ck.diags.error(Code.E0308, v.span, d.name + "." + variant.name + " has no payload",
                "write " + d.name + "." + variant.name + " without parentheses");
            for (BindPat b : Ast.bindings(v)) b.var = binder.bind(b, Type.ERROR);
            return false;
        }
        if (n > 0 && (v.args == null || v.args.size() != n)) {
            ck.diags.error(Code.E0308, v.span, d.name + "." + variant.name + " carries " + n + " value(s); match each one",
                "write " + d.name + "." + variant.name + "(" + "_, ".repeat(n - 1) + "_) or name them");
            for (BindPat b : Ast.bindings(v)) b.var = binder.bind(b, Type.ERROR);
            return false;
        }
        boolean ok = true;
        for (int i = 0; i < n; i++) ok &= pattern(v.args.get(i), variant.payload.get(i), binder);
        return ok;
    }

    boolean structPattern(StructPat sp, Type t, Checker.Binder binder) {
        StructDecl named = sp.qualifier == null ? ck.structs.get(sp.name)
            : ck.aliasScope(sp.qualifier) == null ? null : ck.structs.in(ck.aliasScope(sp.qualifier), sp.name);
        ck.visible(named, sp.span);
        if (!(t instanceof Type.StructT st) || named == null || named != Ast.origin(st.decl())) {
            for (BindPat b : Ast.bindings(sp)) b.var = binder.bind(b, Type.ERROR);
            if (named == null && sp.qualifier == null && !ck.structs.containsKey(sp.name)) {
                ck.diags.error(Code.E0103, sp.span, "unknown struct `" + sp.name + "`", Checker.didYouMean(sp.name, new ArrayList<>(ck.structs.keySet())));
                return false;
            }
            return mismatchedPattern(sp, "pattern of struct `" + sp.name + "`", t);
        }
        if (Type.isSecret(st)) {
            for (BindPat b : Ast.bindings(sp)) b.var = binder.bind(b, Type.ERROR);
            ck.sealedSecret(sp.span, "a pattern cannot open a " + st);
            return false;
        }
        StructDecl d = st.decl();
        sp.decl = d;
        sp.fieldIndexes = new int[sp.fields.size()];
        boolean ok = true;
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < sp.fields.size(); i++) {
            String name = sp.fieldNames.get(i);
            int idx = d.fieldIndex(name);
            Pattern fp = sp.fields.get(i);
            if (idx < 0 || !seen.add(name)) {
                if (idx < 0) {
                    ck.diags.error(Code.E0106, sp.fieldSpans.get(i), "struct `" + d.name + "` has no field `" + name + "`",
                        Checker.didYouMean(name, d.fieldNames()));
                } else {
                    ck.diags.error(Code.E0213, sp.fieldSpans.get(i), "field `" + name + "` is given twice");
                }
                for (BindPat b : Ast.bindings(fp)) b.var = binder.bind(b, Type.ERROR);
                ok = false;
                continue;
            }
            sp.fieldIndexes[i] = idx;
            ok &= pattern(fp, d.fields.get(idx).type, binder);
        }
        return ok;
    }

    /**
     * `p1 | p2`: each alternative is checked against the same type, and binds the same names, of the same types, to the
     * same variables, those the first alternative declares.
     */
    boolean orPattern(OrPat o, Type t, Checker.Binder binder) {
        boolean ok = pattern(o.alts.get(0), t, binder);
        Map<String, LocalVar> first = new LinkedHashMap<>();
        for (BindPat b : Ast.bindings(o.alts.get(0))) if (b.var != null) first.put(b.name, b.var);
        for (int k = 1; k < o.alts.size(); k++) {
            Pattern alt = o.alts.get(k);
            Set<String> bound = new HashSet<>();
            boolean[] bad = {false};
            ok &= pattern(alt, t, (b, bt) -> {
                LocalVar v = first.get(b.name);
                bound.add(b.name);
                if (v == null) {
                    ck.diags.error(Code.E0308, b.span, "`" + b.name + "` is bound in this alternative but not in the first",
                        "every alternative of `|` binds the same names; use _ here, or an arm of its own");
                    bad[0] = true;
                    return null;
                }
                if (!Type.isError(bt) && !Type.isError(v.type) && !bt.equals(v.type)) {
                    ck.diags.error(Code.E0308, b.span, "`" + b.name + "` is " + bt + " here but " + v.type + " in the first alternative",
                        "every alternative of `|` binds each name to a value of one type");
                    bad[0] = true;
                }
                return v;
            });
            for (String name : first.keySet()) {
                if (!bound.contains(name)) {
                    ck.diags.error(Code.E0308, alt.span, "this alternative does not bind `" + name + "`, which the first one does",
                        "every alternative of `|` binds the same names; use an arm of its own for each");
                    bad[0] = true;
                }
            }
            ok &= !bad[0];
        }
        return ok;
    }

    /**
     * What the arms of a match cover: none is unreachable (E0307), and together they take every value (E0306), unless
     * one takes every value at the top. Guarded arms cover nothing. An `if let` (see {@link Match#ifLet}) has the
     * pattern and a final `_`, which is unreachable only when the pattern always matches.
     */
    void coverage(List<Pattern> patterns, List<Boolean> guarded, Type t, Span at, boolean ifLet) {
        List<Pattern> rows = new ArrayList<>();
        Pattern all = null;
        for (int i = 0; i < patterns.size(); i++) {
            Pattern p = patterns.get(i);
            if (ifLet && i == 1) {
                if (!Coverage.useful(rows, p, t)) {
                    Pattern given = patterns.get(0);
                    ck.diags.error(Code.E0307, given.span, "this `if let` always matches: its pattern takes every value of " + t,
                        "take the value apart with a let: let " + exprTextOf(given.span) + ": " + t + " = ...;");
                }
                break;
            }
            String dup = all == null ? ck.duplicate(rows, p, t) : null;
            if (all != null) {
                ck.diags.error(Code.E0307, p.span, "unreachable arm: `" + (all instanceof BindPat b ? b.name : "_")
                    + "` above already matches everything", "move `" + (all instanceof BindPat b ? b.name : "_") + " => { }` to the end");
            } else if (dup != null) {
                ck.diags.error(Code.E0307, p.span, "duplicate pattern" + (dup.isEmpty() ? "" : " " + dup));
            } else if (!Coverage.useful(rows, p, t)) {
                ck.diags.error(Code.E0307, p.span, "unreachable arm: the arms above already match every value it does",
                    "remove it, or move it above the arms that take its values");
            }
            if (!guarded.get(i)) {
                rows.add(p);
                if (all == null && Coverage.takesAll(p)) all = p;
            }
        }
        if (ifLet || all != null) return;
        String missing = missingVariants(rows, t);
        if (missing == null) {
            String w = Coverage.missing(rows, t);
            if (w != null) missing = w.equals("_") ? "values other than the listed ones" : w;
        }
        if (missing != null) {
            ck.diags.error(Code.E0306, at, "match is not exhaustive: missing " + missing, "add arms for them, or add `_ => { }` as the last arm");
        }
    }

    /**
     * The variants of an enum that no arm names at its top, as the message lists them, or null when there are none: then
     * the arms may still miss a value inside a variant, which {@link Coverage#missing} finds.
     */
    static String missingVariants(List<Pattern> rows, Type t) {
        if (!(t instanceof Type.EnumT et)) return null;
        Set<Variant> named = new HashSet<>();
        for (Pattern p : rows) {
            for (Pattern alt : p instanceof OrPat o ? o.alts : List.of(p)) if (alt instanceof VariantPat v) named.add(v.variant);
        }
        List<String> names = new ArrayList<>();
        for (Variant v : et.decl().variants) if (!named.contains(v)) names.add(et.decl().name + "." + v.name);
        return names.isEmpty() ? null : String.join(", ", names);
    }

    static boolean takesPayload(VariantPat v) {
        return v.args == null || v.args.stream().allMatch(Coverage::takesAll);
    }

    static List<String> variantNames(EnumDecl d) {
        return d.variants.stream().map(v -> v.name).toList();
    }
}
