package alang.cgen;

import alang.ast.Ast.*;
import alang.ast.Builtin;
import alang.diag.*;
import alang.interp.Format;
import alang.interp.Values.*;
import alang.types.*;
import java.io.*;
import java.math.BigInteger;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * The C that each builtin ({@link Builtin}) compiles to: part of {@link CGen}, which calls {@link #builtin} for
 * every call of a builtin, and which this calls back to lower arguments and emit statements. The helpers they call
 * are in prelude.c.
 *
 * <p>A builtin is implemented once in each backend, in a class of this name: {@code alang.check.BuiltinCalls}
 * checks it, {@code alang.interp.BuiltinCalls} runs it, and this compiles it, to C that must behave exactly as the
 * interpreter does (CBackendTest). BuiltinsTest fails when one of the three lacks a builtin.
 */
final class BuiltinCalls {
    private final CGen gen;

    BuiltinCalls(CGen gen) {
        this.gen = gen;
    }

    /** The length of xs, an array or list given to the builtin c (lowered to h), after a trap (R0013) if it is empty. */
    String nonEmpty(Call c, Expr xs, String h, String at) {
        String n = CGen.lenOf(xs.type, h);
        String kind = xs.type instanceof Type.ArrayT ? "array" : "list";
        gen.emit("if (" + n + " == 0) AL_TRAP(\"R0013\", \"" + c.builtin.name + "() of an empty " + kind + "\", " + at + ");");
        return n;
    }

    /** The elements of t, an array, list or str, at place: its v or b. */
    static String elems(Type t, String place) {
        return "(" + place + ")." + (t instanceof Type.Str ? "b" : "v");
    }

    /**
     * Argument i of c, converted to elem, to store in a collection: in a temporary, unless an aggregate, which cannot
     * refer to the target (E0208) and so is stored from where it is.
     */
    String element(Call c, int i, Type elem) {
        Expr e = c.args.get(i).expr();
        String v = gen.coerce(gen.lower(e), e.type, elem);
        return Type.isAggregate(elem) ? v : gen.tmp(elem, v);
    }

    /** Traps (R0004) with "{@code what} (capacity cap)" if the collection at place, of capacity cap, is full. */
    void full(String place, int cap, String what, String at) {
        gen.emit("if ((" + place + ").len >= " + cap + "u) AL_TRAP(\"R0004\", \"" + what + " (capacity " + cap + ")\", " + at + ");");
    }

    /** Exchanges two places of type t in a block of its own, through the temporary w. */
    void exchange(Type t, String w, String a, String b) {
        gen.open("{");
        gen.emit(gen.ct(t) + " " + w + " = " + a + ";");
        gen.emit(a + " = " + b + ";");
        gen.emit(b + " = " + w + ";");
        gen.close("}");
    }

    /** A call of the function passed to a builtin such as any or sort_by (c.fnArg), with the given elements: a C bool. */
    String fnArgCall(Call c, String... values) {
        FnDecl f = c.fnArg;
        if (f == null) {
            // A function value in a variable: called through the dispatcher of its type.
            Type.FnT ft = (Type.FnT) c.fnArgLocal.type;
            List<String> args = new ArrayList<>();
            args.add(gen.varRef(c.fnArgLocal));
            for (int i = 0; i < values.length; i++) args.add(Type.isAggregate(ft.params().get(i)) ? "&(" + values[i] + ")" : values[i]);
            args.add(gen.loc(c.span));
            return gen.dispatcher(ft) + "(" + String.join(", ", args) + ")";
        }
        List<String> args = new ArrayList<>();
        for (int i = 0; i < values.length; i++) args.add(Type.isAggregate(f.paramVars.get(i).type) ? "&(" + values[i] + ")" : values[i]);
        if (CGen.takesSite(f)) args.add(gen.loc(c.span));
        return gen.fnName(f) + "(" + String.join(", ", args) + ")";
    }

    /** A C bool: whether the element a comes before b in a heap, by the function passed (c.fnArg) or else as sort orders. */
    String heapBefore(Call c, Type elem, String a, String b) {
        return c.fnArg != null || c.fnArgLocal != null ? fnArgCall(c, a, b) : "(" + gen.cmpExpr(elem, a, b) + ") < 0";
    }

    /** A value of {@code option}, an Option<T>: Option.Some(value) where {@code some} holds, else Option.None. */
    String optionValue(Type option, String some, String value) {
        Variant v = ((Type.EnumT) option).decl().variants.get(1);
        String t = gen.tmp(option, "{0}");
        gen.open("if (" + some + ") {");
        gen.emit(t + ".tag = " + v.index + "u;");
        gen.emit(t + ".u.v_" + v.name + ".p0 = " + value + ";");
        gen.close("}");
        return t;
    }

    /** A value of type t, all zero, where target names (a new temporary if null), then filled by the statement fill gives for it. */
    private String built(Type t, CGen.Into target, UnaryOperator<String> fill) {
        String r = gen.dest(t, target);
        gen.emit(fill.apply(r));
        return r;
    }

    /** The C of a call of a builtin, by the group it is in (Builtin.Group). */
    String builtin(Call c) {
        // A closure given to sort_by, count_if, ...: it copies the variables it reads before the builtin calls it.
        if (c.fnArg != null && c.fnArg.closure != null) {
            for (Arg a : c.args) if (a.expr() instanceof Lambda l) gen.capture(l);
        }
        return switch (c.builtin.group) {
            case CORE -> coreBuiltin(c);
            case MATH -> mathBuiltin(c);
            case CHARS -> charBuiltin(c);
            case TEXT -> textBuiltin(c);
            case DATES -> dateBuiltin(c);
            case COLLECTIONS -> collectionBuiltin(c);
            case SECRETS -> secretBuiltin(c);
        };
    }

    /** The C of a call of a core builtin. */
    private String coreBuiltin(Call c) {
        List<Arg> args = c.args;
        String at = gen.loc(c.span);
        switch (c.builtin) {
            case PRINT -> {
                List<Consumer<String>> vals = new ArrayList<>();
                for (Arg a : args) vals.add(gen.text(a.expr()));
                gen.open("{");
                gen.emit("al_out al_o = al_stdout_sink();");
                for (Consumer<String> v : vals) v.accept("&al_o");
                gen.emit("AL_PUTS(&al_o, \"\\n\");");
                gen.close("}");
                return null;
            }
            case LEN -> {
                Type t = args.get(0).expr().type;
                String v = gen.lower(args.get(0).expr());
                if (t instanceof Type.ArrayT a) {
                    // Used once, so that an array built only for its length is not an unused variable.
                    gen.emit("(void)(" + v + ");");
                    return "INT64_C(" + a.len() + ")";
                }
                return "((int64_t)(" + v + ").len)";
            }
            case CAP -> {
                Type t = args.get(0).expr().type;
                // The argument is evaluated, for its traps (cap(xs[9]), cap(m[k])), and then not needed: used once, so
                // that the index or pointer computed for it is not an unused variable.
                gen.emit("(void)(" + gen.lower(args.get(0).expr()) + ");");
                return "INT64_C(" + Type.capacity(t) + ")";
            }
            case PUSH -> {
                Type t = args.get(0).expr().type;
                String place = gen.lower(args.get(0).expr());
                String vt = element(c, 1, Type.elementOf(t));
                full(place, Type.capacity(t), "push to a full " + (t instanceof Type.Str ? "str" : t instanceof Type.DequeT ? "deque" : "list"), at);
                if (t instanceof Type.DequeT d) {
                    gen.emit(CGen.dequeAt(place, d, "(" + place + ").len") + " = " + vt + ";");
                    gen.emit("(" + place + ").len++;");
                    return null;
                }
                gen.emit(elems(t, place) + "[(" + place + ").len++] = " + vt + ";");
                return null;
            }
            case POP -> {
                Type t = args.get(0).expr().type;
                String place = gen.lower(args.get(0).expr());
                if (t instanceof Type.DequeT d) {
                    gen.emit("if ((" + place + ").len == 0) AL_TRAP(\"R0012\", \"pop from an empty deque\", " + at + ");");
                    gen.emit("(" + place + ").len--;");
                    return gen.tmp(d.elem(), CGen.dequeAt(place, d, "(" + place + ").len"));
                }
                String kind = t instanceof Type.Str ? "str" : "list";
                gen.emit("if ((" + place + ").len == 0) AL_TRAP(\"R0012\", \"pop from an empty " + kind + "\", " + at + ");");
                return gen.tmp(Type.elementOf(t), elems(t, place) + "[--(" + place + ").len]");
            }
            case CLEAR -> {
                String place = gen.lower(args.get(0).expr());
                gen.emit("(" + place + ").len = 0;");
                if (args.get(0).expr().type instanceof Type.DequeT) gen.emit("(" + place + ").head = 0;");
                return null;
            }
            case APPEND -> {
                Type st = args.get(0).expr().type;
                int cap = ((Type.Str) st).cap();
                String place = gen.lower(args.get(0).expr());
                List<Consumer<String>> vals = new ArrayList<>();
                for (int i = 1; i < args.size(); i++) vals.add(gen.text(args.get(i).expr()));
                gen.open("{");
                String sp = gen.fresh();
                gen.emit(gen.ct(st) + " *" + sp + " = &(" + place + ");");
                for (int i = 0; i < vals.size(); i++) {
                    gen.open("{");
                    gen.emit("uint32_t al_before = " + sp + "->len;");
                    gen.emit("al_out al_o = {0, " + sp + "->b, " + cap + "u, " + sp + "->len};");
                    vals.get(i).accept("&al_o");
                    gen.trapIf("al_o.len > " + cap + "u", "R0004", at, CGen.puts("append exceeds str capacity " + cap + " (length "),
                        "al_fmt_u64(&al_e, al_before);", CGen.puts(", appending "), "al_fmt_u64(&al_e, al_o.len - al_before);",
                        CGen.puts(" bytes)"));
                    gen.emit(sp + "->len = al_o.len;");
                    gen.close("}");
                }
                gen.close("}");
                return null;
            }
            case UNWRAP_OR -> {
                Expr o = args.get(0).expr();
                String v = gen.lowerLvalue(o);
                Expr d = args.get(1).expr();
                String dv = gen.coerce(gen.lower(d), d.type, c.type);
                Variant ok = CGen.success(o.type);
                return gen.tmp(c.type, "(" + v + ").tag == " + ok.index + "u ? (" + v + ").u.v_" + ok.name + ".p0 : " + dv);
            }
            case IS_SOME, IS_NONE, IS_OK, IS_ERR -> {
                Expr o = args.get(0).expr();
                String v = gen.lowerLvalue(o);
                boolean yes = c.builtin == Builtin.IS_SOME || c.builtin == Builtin.IS_OK;
                return gen.tmp(Type.BOOL, "(" + v + ").tag " + (yes ? "==" : "!=") + " " + CGen.success(o.type).index + "u");
            }
            case OK_OR -> {
                Expr o = args.get(0).expr();
                String v = gen.lowerLvalue(o);
                Expr d = args.get(1).expr();
                Type.EnumT rt = (Type.EnumT) c.type;
                Variant okV = rt.decl().variants.get(0), errV = rt.decl().variants.get(1);
                String dv = gen.coerce(gen.lower(d), d.type, errV.payload.get(0));
                Variant some = CGen.success(o.type);
                String r = gen.tmp(c.type, "{0}");
                gen.open("if ((" + v + ").tag == " + some.index + "u) {");
                gen.emit(r + ".tag = " + okV.index + "u;");
                gen.emit(r + ".u.v_" + okV.name + ".p0 = " + gen.coerce("(" + v + ").u.v_" + some.name + ".p0", some.payload.get(0),
                    okV.payload.get(0)) + ";");
                gen.close("}");
                gen.open("if ((" + v + ").tag != " + some.index + "u) {");
                gen.emit(r + ".tag = " + errV.index + "u;");
                gen.emit(r + ".u.v_" + errV.name + ".p0 = " + dv + ";");
                gen.close("}");
                return r;
            }
            case OK -> {
                Expr o = args.get(0).expr();
                String v = gen.lowerLvalue(o);
                Variant okV = CGen.success(o.type);
                Variant some = ((Type.EnumT) c.type).decl().variants.get(1);
                String r = gen.tmp(c.type, "{0}");
                gen.open("if ((" + v + ").tag == " + okV.index + "u) {");
                gen.emit(r + ".tag = " + some.index + "u;");
                gen.emit(r + ".u.v_" + some.name + ".p0 = " + gen.coerce("(" + v + ").u.v_" + okV.name + ".p0", okV.payload.get(0),
                    some.payload.get(0)) + ";");
                gen.close("}");
                return r;
            }
            case ASSERT_EQ -> throw new IllegalStateException("assert_eq is an assert statement");
            case PANIC -> {
                // The message is written into the trap's, as print writes it: an f-string or fixed(...) without a str.
                Consumer<String> msg = gen.text(args.get(0).expr());
                gen.open("{");
                gen.emit("al_out al_e = al_trap_begin(\"R0010\");");
                gen.emit(CGen.puts("panic: "));
                msg.accept("&al_e");
                gen.emit("al_trap_end(&al_e, " + at + ");");
                gen.close("}");
                return null;
            }
            default -> throw new IllegalStateException(c.builtin.name);
        }
    }

    /** The C of a call of a math builtin. */
    private String mathBuiltin(Call c) {
        List<Arg> args = c.args;
        String at = gen.loc(c.span);
        switch (c.builtin) {
            case CHECKED_ADD, CHECKED_SUB, CHECKED_MUL, CHECKED_DIV -> {
                Type it = args.get(0).expr().type;
                PrimKind k = Type.kind(it);
                String a = gen.tmp(it, gen.lower(args.get(0).expr()));
                String b = gen.tmp(it, gen.lower(args.get(1).expr()));
                int op = c.builtin == Builtin.CHECKED_ADD ? 0 : c.builtin == Builtin.CHECKED_SUB ? 1 : c.builtin == Builtin.CHECKED_MUL ? 2 : 3;
                String r = gen.fresh();
                gen.emit((k.signed ? "int64_t " : "uint64_t ") + r + " = 0;");
                String fits = gen.tmp(Type.BOOL, k.signed
                    ? "al_checked_s((int64_t)" + a + ", (int64_t)" + b + ", " + op + ", INT" + k.bits + "_MIN, INT" + k.bits + "_MAX, &" + r + ")"
                    : "al_checked_u((uint64_t)" + a + ", (uint64_t)" + b + ", " + op + ", UINT" + k.bits + "_MAX, &" + r + ")");
                return optionValue(c.type, fits, "(" + CGen.cPrim(k) + ")" + r);
            }
            case CHECKED_POW -> {
                Type xt = args.get(0).expr().type;
                Type nt = args.get(1).expr().type;
                PrimKind k = Type.kind(xt);
                String x = gen.tmp(xt, gen.lower(args.get(0).expr()));
                String n = gen.tmp(nt, gen.lower(args.get(1).expr()));
                String r = gen.fresh();
                gen.emit((k.signed ? "int64_t " : "uint64_t ") + r + " = 0;");
                String fits = gen.tmp(Type.BOOL, (Type.kind(nt).signed ? n + " >= 0 && " : "") + (k.signed
                    ? "al_checked_pow_s((int64_t)" + x + ", (uint64_t)" + n + ", INT" + k.bits + "_MIN, INT" + k.bits + "_MAX, &" + r + ")"
                    : "al_checked_pow_u((uint64_t)" + x + ", (uint64_t)" + n + ", UINT" + k.bits + "_MAX, &" + r + ")"));
                return optionValue(c.type, fits, "(" + CGen.cPrim(k) + ")" + r);
            }
            case MOD_INVERSE -> {
                Type it = args.get(0).expr().type;
                PrimKind k = Type.kind(it);
                String a = gen.tmp(it, gen.lower(args.get(0).expr()));
                String m = gen.tmp(it, gen.lower(args.get(1).expr()));
                String r = gen.fresh();
                gen.emit("uint64_t " + r + " = 0;");
                String found = gen.tmp(Type.BOOL, k.signed
                    ? "al_mod_inverse_s((int64_t)" + a + ", (int64_t)" + m + ", &" + r + ", " + at + ")"
                    : "al_mod_inverse_u((uint64_t)" + a + ", (uint64_t)" + m + ", &" + r + ", " + at + ")");
                return optionValue(c.type, found, "(" + CGen.cPrim(k) + ")" + r);
            }
            case REM_EUCLID, DIV_EUCLID -> {
                PrimKind k = Type.kind(c.type);
                String a = gen.tmp(c.type, gen.lower(args.get(0).expr()));
                String m = gen.tmp(c.type, gen.lower(args.get(1).expr()));
                boolean rem = c.builtin == Builtin.REM_EUCLID;
                gen.emit("if (" + m + " == 0) al_div_zero(\"" + c.builtin.name + " by zero\", " + at + ");");
                // a % m in C, without the undefined MIN % -1.
                String r = k.signed ? "(" + m + " == -1 ? 0 : (" + CGen.cPrim(k) + ")(" + a + " % " + m + "))" : "(" + a + " % " + m + ")";
                if (rem) {
                    String v = gen.tmp(c.type, r);
                    if (k.signed) gen.emit("if (" + v + " < 0) " + v + " = (" + CGen.cPrim(k) + ")(" + m + " < 0 ? " + v + " - " + m + " : " + v + " + " + m + ");");
                    return v;
                }
                String q = gen.tmp(c.type, gen.arith(BinOp.DIV, k, k, a, m, c.span));
                if (k.signed) gen.emit("if (" + r + " < 0) " + q + " = (" + CGen.cPrim(k) + ")(" + m + " > 0 ? " + q + " - 1 : " + q + " + 1);");
                return q;
            }
            case MUL_MOD, POW_MOD -> {
                PrimKind k = Type.kind(c.type);
                String a = gen.tmp(c.type, gen.lower(args.get(0).expr()));
                String b = gen.tmp(c.type, gen.lower(args.get(1).expr()));
                String m = gen.tmp(c.type, gen.lower(args.get(2).expr()));
                String fn = c.builtin == Builtin.MUL_MOD ? "al_mul_mod_" : "al_pow_mod_";
                return gen.tmp(c.type, "(" + CGen.cPrim(k) + ")" + (k.signed
                    ? fn + "s((int64_t)" + a + ", (int64_t)" + b + ", (int64_t)" + m + ", " + at + ")"
                    : fn + "u((uint64_t)" + a + ", (uint64_t)" + b + ", (uint64_t)" + m + ", " + at + ")"));
            }
            case ABS -> {
                PrimKind k = Type.kind(c.type);
                String v = gen.tmp(c.type, gen.lower(args.get(0).expr()));
                if (k.isFloat) return "((" + CGen.cPrim(k) + ")fabs(" + v + "))";
                return gen.tmp(c.type, "al_abs_" + k.name + "(" + v + ", " + at + ")");
            }
            case MIN, MAX -> { return minOrMax(c); }
            case SUM, PRODUCT -> { return sumOrProduct(c); }
            case SQRT, FLOOR, CEIL -> {
                PrimKind k = Type.kind(c.type);
                String v = gen.lower(args.get(0).expr());
                String name = c.builtin.name + (k == PrimKind.F32 ? "f" : "");
                return "((" + CGen.cPrim(k) + ")" + name + "(" + v + "))";
            }
            case EXP, LOG, LOG2, LOG10, SIN, COS, TAN, ASIN, ACOS, ATAN, CBRT, TANH -> {
                PrimKind k = Type.kind(c.type);
                String v = gen.lower(args.get(0).expr());
                return gen.tmp(c.type, "(" + CGen.cPrim(k) + ")al_m_" + c.builtin.name + "((double)(" + v + "))");
            }
            case ATAN2 -> {
                PrimKind k = Type.kind(c.type);
                String y = gen.tmp(c.type, gen.lower(args.get(0).expr()));
                String x = gen.tmp(c.type, gen.lower(args.get(1).expr()));
                return gen.tmp(c.type, "(" + CGen.cPrim(k) + ")al_m_atan2((double)" + y + ", (double)" + x + ")");
            }
            case ROUND, TRUNC -> {
                PrimKind k = Type.kind(c.type);
                String v = gen.lower(args.get(0).expr());
                if (args.size() == 2) {
                    String x = gen.tmp(c.type, v);
                    Type dt = args.get(1).expr().type;
                    String d = gen.tmp(dt, gen.lower(args.get(1).expr()));
                    boolean signed = Type.kind(dt).signed;
                    gen.rangeTrap((signed ? "(" + d + ") < 0 || " : "") + "(" + d + ") > " + Format.MAX_DECIMALS + (signed ? "" : "u"),
                        "round() needs 0 to " + Format.MAX_DECIMALS + " decimals, found ", dt, d, at);
                    return gen.tmp(c.type, "(" + CGen.cPrim(k) + ")al_round_to((double)" + x + ", (int64_t)(" + d + "), "
                        + (k == PrimKind.F32 ? 1 : 0) + ")");
                }
                return gen.tmp(c.type, "(" + CGen.cPrim(k) + ")al_" + c.builtin.name + "((double)(" + v + "))");
            }
            case IS_NAN, IS_FINITE -> {
                String v = gen.tmp(args.get(0).expr().type, gen.lower(args.get(0).expr()));
                return gen.tmp(Type.BOOL, (c.builtin == Builtin.IS_NAN ? "isnan(" : "isfinite(") + v + ") != 0");
            }
            case CLAMP -> {
                String x = gen.tmp(c.type, gen.lower(args.get(0).expr()));
                String lo = gen.tmp(c.type, gen.lower(args.get(1).expr()));
                String hi = gen.tmp(c.type, gen.lower(args.get(2).expr()));
                gen.trapIf("!(" + lo + " <= " + hi + ")", "R0013", at, CGen.puts("clamp needs lo <= hi, found lo "),
                    gen.fmtStmt(c.type, "&al_e", lo, "0"), CGen.puts(" and hi "), gen.fmtStmt(c.type, "&al_e", hi, "0"));
                return gen.tmp(c.type, x + " < " + lo + " ? " + lo + " : (" + x + " > " + hi + " ? " + hi + " : " + x + ")");
            }
            case POW -> {
                PrimKind k = Type.kind(c.type);
                if (k.isFloat) {
                    String x = gen.tmp(c.type, gen.lower(args.get(0).expr()));
                    String n = gen.tmp(c.type, gen.lower(args.get(1).expr()));
                    return gen.tmp(c.type, "(" + CGen.cPrim(k) + ")al_m_pow((double)" + x + ", (double)" + n + ")");
                }
                String x = gen.tmp(c.type, gen.lower(args.get(0).expr()));
                PrimKind nk = Type.kind(args.get(1).expr().type);
                String n = gen.lower(args.get(1).expr());
                String exp = gen.tmp(Type.U64, nk.signed ? "al_pow_exp((int64_t)(" + n + "), " + at + ")" : "(uint64_t)(" + n + ")");
                String call = k.signed
                    ? "al_pow_s((int64_t)" + x + ", " + exp + ", INT" + k.bits + "_MIN, INT" + k.bits + "_MAX"
                    : "al_pow_u((uint64_t)" + x + ", " + exp + ", UINT" + k.bits + "_MAX";
                return gen.tmp(c.type, "(" + CGen.cPrim(k) + ")" + call + ", \"" + k.name + "\", " + at + ")");
            }
            case GCD, LCM -> {
                PrimKind k = Type.kind(c.type);
                String a = gen.tmp(c.type, gen.lower(args.get(0).expr()));
                String b = gen.tmp(c.type, gen.lower(args.get(1).expr()));
                String ma = k.signed ? "al_mag((int64_t)" + a + ")" : "(uint64_t)" + a;
                String mb = k.signed ? "al_mag((int64_t)" + b + ")" : "(uint64_t)" + b;
                String hi = "(uint64_t)" + (k.signed ? "INT" : "UINT") + k.bits + "_MAX";
                return gen.tmp(c.type, "(" + CGen.cPrim(k) + ")al_" + c.builtin.name + "(" + ma + ", " + mb + ", " + hi + ", \""
                    + k.name + "\", " + at + ")");
            }
            case ISQRT -> {
                PrimKind k = Type.kind(c.type);
                String a = gen.tmp(c.type, gen.lower(args.get(0).expr()));
                if (k.signed) gen.rangeTrap(a + " < 0", "isqrt() needs a number >= 0, found ", c.type, a, at);
                return gen.tmp(c.type, "(" + CGen.cPrim(k) + ")al_isqrt((uint64_t)" + a + ")");
            }
            case COUNT_ONES, LEADING_ZEROS, TRAILING_ZEROS -> {
                PrimKind k = Type.kind(args.get(0).expr().type);
                String a = gen.tmp(args.get(0).expr().type, gen.lower(args.get(0).expr()));
                int op = c.builtin == Builtin.COUNT_ONES ? 0 : c.builtin == Builtin.LEADING_ZEROS ? 1 : 2;
                return gen.tmp(Type.I64, "al_bits((uint64_t)" + (k.signed ? "(int64_t)" : "") + a + ", " + k.bits + ", " + op + ")");
            }
            case ROTL, ROTR -> {
                PrimKind k = Type.kind(c.type);
                PrimKind nk = Type.kind(args.get(1).expr().type);
                String a = gen.tmp(c.type, gen.lower(args.get(0).expr()));
                String n = gen.tmp(args.get(1).expr().type, gen.lower(args.get(1).expr()));
                String mod = nk.signed ? "(uint64_t)((((int64_t)" + n + " % " + k.bits + ") + " + k.bits + ") % " + k.bits + ")"
                    : "((uint64_t)" + n + " % " + k.bits + ")";
                String s = gen.tmp(Type.U64, mod);
                if (c.builtin == Builtin.ROTR) gen.emit(s + " = (" + k.bits + " - " + s + ") % " + k.bits + ";");
                String r = "al_rotl((uint64_t)" + (k.signed ? "(int64_t)" : "") + a + ", " + k.bits + ", " + s + ")";
                return gen.tmp(c.type, k.signed ? "al_wrap_" + k.name + "((uint" + k.bits + "_t)" + r + ")" : "(" + CGen.cPrim(k) + ")" + r);
            }
            case WRAPPING_ADD, WRAPPING_SUB, WRAPPING_MUL, SATURATING_ADD, SATURATING_SUB, SATURATING_MUL -> {
                PrimKind k = Type.kind(c.type);
                String a = gen.tmp(c.type, gen.lower(args.get(0).expr()));
                String b = gen.tmp(c.type, gen.lower(args.get(1).expr()));
                int op = switch (c.builtin) {
                    case WRAPPING_ADD, SATURATING_ADD -> 0;
                    case WRAPPING_SUB, SATURATING_SUB -> 1;
                    default -> 2;
                };
                boolean wrap = c.builtin.name.startsWith("wrapping");
                String s = k.signed ? "(int64_t)" : "";
                if (wrap) {
                    String r = "al_wrapping((uint64_t)" + s + a + ", (uint64_t)" + s + b + ", " + op + ")";
                    return gen.tmp(c.type, k.signed ? "al_wrap_" + k.name + "((uint" + k.bits + "_t)" + r + ")" : "(" + CGen.cPrim(k) + ")" + r);
                }
                return gen.tmp(c.type, "(" + CGen.cPrim(k) + ")" + (k.signed
                    ? "al_sat_s((int64_t)" + a + ", (int64_t)" + b + ", " + op + ", INT" + k.bits + "_MIN, INT" + k.bits + "_MAX)"
                    : "al_sat_u((uint64_t)" + a + ", (uint64_t)" + b + ", " + op + ", UINT" + k.bits + "_MAX)"));
            }
            case ABS_DIFF -> {
                PrimKind k = Type.kind(c.type);
                String a = gen.tmp(c.type, gen.lower(args.get(0).expr()));
                String b = gen.tmp(c.type, gen.lower(args.get(1).expr()));
                if (k.isFloat) return gen.tmp(c.type, (k == PrimKind.F32 ? "fabsf(" : "fabs(") + gen.arith(BinOp.SUB, k, k, a, b, c.span) + ")");
                if (!k.signed) return gen.tmp(c.type, "(" + CGen.cPrim(k) + ")(" + a + " > " + b + " ? " + a + " - " + b + " : " + b + " - " + a + ")");
                String d = gen.tmp(Type.U64, a + " > " + b + " ? (uint64_t)(int64_t)" + a + " - (uint64_t)(int64_t)" + b
                    + " : (uint64_t)(int64_t)" + b + " - (uint64_t)(int64_t)" + a);
                gen.emit("if (" + d + " > (uint64_t)INT" + k.bits + "_MAX) al_overflow(\"abs_diff\", \"" + k.name + "\", " + at + ");");
                return "((" + CGen.cPrim(k) + ")" + d + ")";
            }
            case SIGN -> {
                PrimKind k = Type.kind(c.type);
                String x = gen.tmp(c.type, gen.lower(args.get(0).expr()));
                if (k.isFloat) return gen.tmp(c.type, "(" + x + " > 0 ? 1.0 : " + x + " < 0 ? -1.0 : " + x + ")");
                return gen.tmp(c.type, "(" + CGen.cPrim(k) + ")" + (k.signed ? "((" + x + " > 0) - (" + x + " < 0))" : "(" + x + " != 0)"));
            }
            case MEAN, MEDIAN, VARIANCE, STDDEV -> {
                Expr xs = args.get(0).expr();
                String h = gen.lowerLvalue(xs);
                String n = nonEmpty(c, xs, h, at);
                String i = gen.fresh();
                if (c.builtin == Builtin.MEDIAN) {
                    String buf = gen.fresh();
                    String r = gen.tmp(Type.F64, "0.0");
                    long cap = Math.max(1, xs.type instanceof Type.ArrayT arr ? arr.len() : Type.capacity(xs.type));
                    gen.open("{");
                    gen.emit("double " + buf + "[" + cap + "];");
                    gen.openLoop(i, "for (" + i + " = 0; " + i + " < " + n + "; " + i + "++) {");
                    gen.emit(buf + "[" + i + "] = (double)(" + h + ").v[" + i + "];");
                    gen.close(2);
                    gen.emit("al_heapsort(" + buf + ", " + n + ", sizeof(double), " + gen.ordFn(Type.F64) + ");");
                    gen.emit(r + " = " + n + " % 2u == 1u ? " + buf + "[" + n + " / 2u] : (" + buf + "[" + n + " / 2u - 1u] + " + buf
                        + "[" + n + " / 2u]) / 2.0;");
                    gen.close("}");
                    return r;
                }
                String sum = gen.tmp(Type.F64, "0.0");
                gen.openLoop(i, "for (" + i + " = 0; " + i + " < " + n + "; " + i + "++) {");
                gen.emit(sum + " = " + sum + " + (double)(" + h + ").v[" + i + "];");
                gen.close(2);
                String mean = gen.tmp(Type.F64, sum + " / (double)" + n);
                if (c.builtin == Builtin.MEAN) return mean;
                String sq = gen.tmp(Type.F64, "0.0");
                String j = gen.fresh();
                gen.openLoop(j, "for (" + j + " = 0; " + j + " < " + n + "; " + j + "++) {");
                gen.emit("double al_d = (double)(" + h + ").v[" + j + "] - " + mean + ";");
                gen.emit(sq + " = " + sq + " + al_rnd(al_d * al_d);");
                gen.close(2);
                String v = gen.tmp(Type.F64, sq + " / (double)" + n);
                return c.builtin == Builtin.VARIANCE ? v : gen.tmp(Type.F64, "sqrt(" + v + ")");
            }
            case RANDOM_U64, RANDOM_INT, RANDOM_F64 -> {
                String rng = "(uint64_t *)&(" + gen.lower(args.get(0).expr()) + ")";
                if (c.builtin == Builtin.RANDOM_INT) {
                    String lo = gen.tmp(Type.I64, gen.lower(args.get(1).expr()));
                    String hi = gen.tmp(Type.I64, gen.lower(args.get(2).expr()));
                    return gen.tmp(Type.I64, "al_rand_int(" + rng + ", " + lo + ", " + hi + ", " + at + ")");
                }
                return gen.tmp(c.type, c.builtin == Builtin.RANDOM_U64 ? "al_rand_next(" + rng + ")" : "al_rand_f64(" + rng + ")");
            }
            case DIV_ROUND -> {
                PrimKind k = Type.kind(c.type);
                String a = gen.tmp(c.type, gen.lower(args.get(0).expr()));
                String b = gen.tmp(c.type, gen.lower(args.get(1).expr()));
                gen.emit("if (" + b + " == 0) al_div_zero(\"div_round by zero\", " + at + ");");
                String q = gen.tmp(c.type, gen.arith(BinOp.DIV, k, k, a, b, c.span));
                String r = gen.tmp(c.type, k.signed ? "(" + b + " == -1 ? 0 : (" + CGen.cPrim(k) + ")(" + a + " % " + b + "))" : "(" + CGen.cPrim(k) + ")(" + a + " % " + b + ")");
                if (k.signed) {
                    gen.emit("if (" + r + " != 0 && al_mag((int64_t)" + r + ") >= al_mag((int64_t)" + b + ") - al_mag((int64_t)" + r + ")) " + q
                        + " = (" + CGen.cPrim(k) + ")((" + a + " < 0) == (" + b + " < 0) ? " + q + " + 1 : " + q + " - 1);");
                } else {
                    gen.emit("if (" + r + " != 0 && " + r + " >= " + b + " - " + r + ") " + q + " = (" + CGen.cPrim(k) + ")(" + q + " + 1u);");
                }
                return q;
            }
            case DIV_CEIL -> {
                PrimKind k = Type.kind(c.type);
                String a = gen.tmp(c.type, gen.lower(args.get(0).expr()));
                String b = gen.tmp(c.type, gen.lower(args.get(1).expr()));
                gen.emit("if (" + b + " == 0) al_div_zero(\"div_ceil by zero\", " + at + ");");
                String q = gen.tmp(c.type, gen.arith(BinOp.DIV, k, k, a, b, c.span));
                // a % b in C, without the undefined MIN % -1; a remainder has the sign of a.
                gen.emit("if (" + (k.signed ? b + " != -1 && " : "") + a + " % " + b + " != 0"
                    + (k.signed ? " && (" + a + " < 0) == (" + b + " < 0)" : "") + ") " + q + " = (" + CGen.cPrim(k) + ")(" + q + " + 1);");
                return q;
            }
            case ALLOCATE -> {
                String total = gen.tmp(Type.I64, gen.lower(args.get(0).expr()));
                Expr ws = args.get(1).expr();
                String h = gen.lowerLvalue(ws);
                String n = CGen.lenOf(ws.type, h);
                String r = gen.tmp(c.type, "{0}");
                long cap = Math.max(1, ((Type.ListT) c.type).cap());
                gen.open("{");
                gen.emit("uint64_t al_rem[" + cap + "];");
                gen.emit("al_allocate(" + r + ".v, al_rem, (" + h + ").v, " + n + ", " + total + ", " + at + ");");
                gen.close("}");
                gen.emit(r + ".len = " + n + ";");
                return r;
            }
            case PERCENTILE, MODE -> {
                Expr xs = args.get(0).expr();
                String h = gen.lowerLvalue(xs);
                boolean pct = c.builtin == Builtin.PERCENTILE;
                String p = pct ? gen.tmp(Type.F64, gen.lower(args.get(1).expr())) : null;
                String n = nonEmpty(c, xs, h, at);
                Type elem = Type.elementOf(xs.type);
                Type bt = pct ? Type.F64 : elem;
                String i = gen.fresh();
                String buf = gen.fresh();
                String r = gen.tmp(c.type, pct ? "0.0" : "0");
                long cap = Math.max(1, xs.type instanceof Type.ArrayT arr ? arr.len() : Type.capacity(xs.type));
                if (pct) {
                    gen.rangeTrap("!(" + p + " >= 0.0 && " + p + " <= 100.0)", "percentile() needs a percentile from 0.0 to 100.0, found ",
                        Type.F64, p, at);
                }
                gen.open("{");
                gen.emit(gen.ct(bt) + " " + buf + "[" + cap + "];");
                gen.openLoop(i, "for (" + i + " = 0; " + i + " < " + n + "; " + i + "++) {");
                gen.emit(buf + "[" + i + "] = (" + gen.ct(bt) + ")(" + h + ").v[" + i + "];");
                gen.close(2);
                gen.emit("al_heapsort(" + buf + ", " + n + ", sizeof " + buf + "[0], " + gen.ordFn(bt) + ");");
                if (pct) {
                    gen.emit(r + " = al_percentile(" + buf + ", " + n + ", " + p + ");");
                } else {
                    String j = gen.fresh();
                    String best = gen.fresh();
                    gen.emit("uint32_t " + best + " = 0, " + j + ";");
                    gen.openLoop(i, "for (" + i + " = 0; " + i + " < " + n + "; " + i + " = " + j + ") {");
                    gen.emit("for (" + j + " = " + i + "; " + j + " < " + n + " && " + buf + "[" + j + "] == " + buf + "[" + i + "]; " + j + "++) {}");
                    gen.emit("if (" + j + " - " + i + " > " + best + ") {");
                    gen.emit("    " + best + " = " + j + " - " + i + ";");
                    gen.emit("    " + r + " = " + buf + "[" + i + "];");
                    gen.emit("}");
                    gen.close(2);
                }
                gen.close("}");
                return r;
            }
            case HYPOT -> {
                PrimKind k = Type.kind(c.type);
                String x = gen.tmp(c.type, gen.lower(args.get(0).expr()));
                String y = gen.tmp(c.type, gen.lower(args.get(1).expr()));
                return gen.tmp(c.type, "(" + CGen.cPrim(k) + ")al_m_hypot((double)" + x + ", (double)" + y + ")");
            }
            case TRY_CONVERT -> { return tryConvert(c); }
            case SWAP_BYTES -> {
                PrimKind k = Type.kind(c.type);
                String v = gen.tmp(c.type, gen.lower(args.get(0).expr()));
                return gen.tmp(c.type, "(" + CGen.cPrim(k) + ")al_bswap((uint64_t)(" + v + "), " + k.bits / 8 + ")");
            }
            default -> throw new IllegalStateException(c.builtin.name);
        }
    }

    /** The C of a call of a character builtin. */
    private String charBuiltin(Call c) {
        List<Arg> args = c.args;
        switch (c.builtin) {
            case IS_DIGIT, IS_ALPHA, IS_ALNUM, IS_SPACE, IS_UPPER, IS_LOWER, IS_HEX_DIGIT, IS_PUNCT -> {
                if (args.get(0).expr().type.equals(Type.U32)) {
                    // A code point, classed by the Unicode tables of the prelude.
                    String cp = gen.tmp(Type.U32, gen.lower(args.get(0).expr()));
                    int cls = switch (c.builtin) {
                        case IS_ALPHA -> 0;
                        case IS_DIGIT -> 1;
                        case IS_UPPER -> 2;
                        case IS_LOWER -> 3;
                        case IS_PUNCT -> 4;
                        case IS_SPACE -> 5;
                        default -> 6;
                    };
                    if (c.builtin == Builtin.IS_HEX_DIGIT) {
                        return gen.tmp(Type.BOOL, "(" + cp + " >= 48u && " + cp + " <= 57u) || (" + cp + " >= 97u && " + cp + " <= 102u) || ("
                            + cp + " >= 65u && " + cp + " <= 70u)");
                    }
                    return gen.tmp(Type.BOOL, "al_uc_is(" + cls + ", " + cp + ")");
                }
                String ch = gen.tmp(Type.U8, gen.lower(args.get(0).expr()));
                String digit = "(" + ch + " >= 48 && " + ch + " <= 57)";
                String upper = "(" + ch + " >= 65 && " + ch + " <= 90)";
                String lowerCase = "(" + ch + " >= 97 && " + ch + " <= 122)";
                return gen.tmp(Type.BOOL, switch (c.builtin) {
                    case IS_DIGIT -> digit;
                    case IS_ALPHA -> upper + " || " + lowerCase;
                    case IS_ALNUM -> upper + " || " + lowerCase + " || " + digit;
                    case IS_SPACE -> "al_is_space(" + ch + ") != 0";
                    case IS_UPPER -> upper;
                    case IS_HEX_DIGIT -> digit + " || (" + ch + " >= 97 && " + ch + " <= 102) || (" + ch + " >= 65 && " + ch + " <= 70)";
                    case IS_PUNCT -> "(" + ch + " > 32 && " + ch + " < 127) && !(" + upper + " || " + lowerCase + " || " + digit + ")";
                    default -> lowerCase;
                });
            }
            case TO_UPPER, TO_LOWER -> {
                boolean up = c.builtin == Builtin.TO_UPPER;
                Expr a = args.get(0).expr();
                if (a.type instanceof Type.Str) {
                    String v = gen.lowerLvalue(a);
                    return built(c.type, null, r -> r + ".len = al_case_into(" + r + ".b, (" + v + ").b, (" + v + ").len, "
                        + (up ? 1 : 0) + ");");
                }
                if (a.type.equals(Type.U32)) return gen.tmp(Type.U32, "al_uc_case(" + gen.lower(a) + ", " + (up ? 1 : 0) + ")");
                String ch = gen.tmp(Type.U8, gen.lower(a));
                return gen.tmp(Type.U8, up ? "(uint8_t)(" + ch + " >= 97 && " + ch + " <= 122 ? " + ch + " - 32 : " + ch + ")"
                    : "(uint8_t)(" + ch + " >= 65 && " + ch + " <= 90 ? " + ch + " + 32 : " + ch + ")");
            }
            case IS_ASCII -> {
                Expr a = args.get(0).expr();
                if (a.type instanceof Type.Str) {
                    String v = gen.lowerLvalue(a);
                    return gen.tmp(Type.BOOL, "al_is_ascii((" + v + ").b, (" + v + ").len)");
                }
                return gen.tmp(Type.BOOL, "(" + gen.lower(a) + ") < 128");
            }
            default -> throw new IllegalStateException(c.builtin.name);
        }
    }

    /** The C of a call of a text builtin. */
    private String textBuiltin(Call c) {
        List<Arg> args = c.args;
        String at = gen.loc(c.span);
        switch (c.builtin) {
            case PARSE_I64, PARSE_F64 -> {
                String v = gen.lowerLvalue(args.get(0).expr());
                boolean i64 = c.builtin == Builtin.PARSE_I64;
                String base = args.size() == 2 ? gen.radix(c, args.get(1).expr()) : null;
                String r = gen.fresh();
                gen.emit((i64 ? "int64_t " : "double ") + r + " = 0;");
                String fits = gen.tmp(Type.BOOL, base != null
                    ? "al_parse_i64_base_opt((" + v + ").b, (" + v + ").len, (int)" + base + ", &" + r + ")"
                    : (i64 ? "al_parse_i64_opt((" : "al_parse_f64_opt((") + v + ").b, (" + v + ").len, &" + r + ")");
                return optionValue(c.type, fits, r);
            }
            case COUNT, LAST_INDEX_OF -> {
                boolean count = c.builtin == Builtin.COUNT;
                Expr xs = args.get(0).expr();
                String h = gen.lowerLvalue(xs);
                if (xs.type instanceof Type.Str) {
                    String[] p = gen.pattern(args.get(1).expr());
                    return gen.tmp(Type.I64, (count ? "al_count_bytes((" : "al_find_last_bytes((") + h + ").b, (" + h + ").len, " + p[0]
                        + ", " + p[1] + (count ? ", " + at : "") + ")");
                }
                Expr needle = args.get(1).expr();
                String x = gen.lowerLvalue(needle);
                Type elem = Type.elementOf(xs.type);
                String n = CGen.lenOf(xs.type, h);
                String r = gen.tmp(Type.I64, count ? "0" : "-1");
                String i = gen.fresh();
                if (count) {
                    gen.openLoop(i, "for (" + i + " = 0; " + i + " < " + n + "; " + i + "++) {");
                    gen.emit("if (" + gen.eqExpr(elem, needle.type, "(" + h + ").v[" + i + "]", x) + " != 0) " + r + "++;");
                    gen.close(2);
                    return r;
                }
                gen.openLoop(i, "for (" + i + " = " + n + "; " + i + " > 0; " + i + "--) {");
                gen.open("if (" + gen.eqExpr(elem, needle.type, "(" + h + ").v[" + i + " - 1]", x) + " != 0) {");
                gen.emit(r + " = (int64_t)" + i + " - 1;");
                gen.emit("break;");
                gen.close(3);
                return r;
            }
            case CONTAINS, INDEX_OF -> {
                Expr xs = args.get(0).expr();
                if (xs.type instanceof Type.DequeT d) {
                    String h = gen.lowerLvalue(xs);
                    String key = gen.keyLvalue(args.get(1).expr(), d.elem());
                    String found = gen.tmp(Type.BOOL, "0");
                    String i = gen.fresh();
                    gen.open("{");
                    gen.emit("uint32_t " + i + ";");
                    gen.open("for (" + i + " = 0; " + i + " < (" + h + ").len; " + i + "++) {");
                    gen.emit("if (!" + gen.eqExpr(d.elem(), d.elem(), CGen.dequeAt(h, d, i), key) + ") continue;");
                    gen.emit(found + " = 1;");
                    gen.emit("break;");
                    gen.close("}");
                    gen.close("}");
                    return found;
                }
                if (xs.type instanceof Type.MapT || xs.type instanceof Type.SetT) {
                    Type kt = xs.type instanceof Type.MapT mt ? mt.key() : ((Type.SetT) xs.type).elem();
                    String h = gen.lowerLvalue(xs);
                    String key = gen.keyLvalue(args.get(1).expr(), kt);
                    String found = gen.fresh();
                    gen.emit("int " + found + ";");
                    gen.emit("(void)al_find_" + gen.keyedFns(xs.type) + "(&(" + h + "), &" + key + ", &" + found + ");");
                    return gen.tmp(Type.BOOL, found + " != 0");
                }
                String h = gen.lowerLvalue(xs);
                String at0;
                boolean str = xs.type instanceof Type.Str;
                String[] p = str ? gen.pattern(args.get(1).expr()) : null;
                Expr needle = args.get(1).expr();
                String x = str ? null : gen.lowerLvalue(needle);
                String start = "0";
                if (args.size() == 3) {
                    String pos = gen.position(args.get(2).expr());
                    start = gen.tmp(Type.U32, "al_pos_at_most(" + pos + ", " + (str ? "(" + h + ").len" : CGen.lenOf(xs.type, h)) + ", \"index_of start\", " + at + ")");
                }
                if (str) {
                    at0 = gen.tmp(Type.I64, "al_find_bytes((" + h + ").b, (" + h + ").len, " + p[0] + ", " + p[1] + ", " + start + ")");
                } else {
                    Type elem = Type.elementOf(xs.type);
                    String n = CGen.lenOf(xs.type, h);
                    at0 = gen.tmp(Type.I64, "-1");
                    String i = gen.fresh();
                    gen.openLoop(i, "for (" + i + " = " + start + "; " + i + " < " + n + "; " + i + "++) {");
                    gen.open("if (" + gen.eqExpr(elem, needle.type, "(" + h + ").v[" + i + "]", x) + " != 0) {");
                    gen.emit(at0 + " = (int64_t)" + i + ";");
                    gen.emit("break;");
                    gen.close(3);
                }
                return c.builtin == Builtin.CONTAINS ? gen.tmp(Type.BOOL, at0 + " >= 0") : at0;
            }
            case STARTS_WITH, ENDS_WITH -> {
                String v = gen.lowerLvalue(args.get(0).expr());
                String[] p = gen.pattern(args.get(1).expr());
                String fn = c.builtin == Builtin.STARTS_WITH ? "al_starts_with" : "al_ends_with";
                return gen.tmp(Type.BOOL, fn + "((" + v + ").b, (" + v + ").len, " + p[0] + ", " + p[1] + ")");
            }
            case SLICE -> {
                Type t = args.get(0).expr().type;
                String v = gen.lowerLvalue(args.get(0).expr());
                String from = gen.position(args.get(1).expr());
                String to = gen.position(args.get(2).expr());
                String len = t instanceof Type.ArrayT arr ? arr.len() + "u" : "(" + v + ").len";
                String f = gen.tmp(Type.U32, "0");
                String n = gen.tmp(Type.U32, "al_slice(" + from + ", " + to + ", " + len + ", &" + f + ", " + at + ")");
                String r = gen.tmp(c.type, "{0}");
                if (t instanceof Type.Str) {
                    gen.emit(r + ".len = al_copy_bytes(" + r + ".b, (" + v + ").b + " + f + ", " + n + ");");
                } else {
                    String i = gen.fresh();
                    gen.scopedLoop(i, "for (" + i + " = 0; " + i + " < " + n + "; " + i + "++) " + r + ".v[" + i + "] = (" + v + ").v[" + f + " + " + i + "];");
                    gen.emit(r + ".len = " + n + ";");
                }
                return r;
            }
            case TRIM, TRIM_START, TRIM_END -> {
                String v = gen.lowerLvalue(args.get(0).expr());
                if (args.size() == 2) {
                    String[] p = gen.pattern(args.get(1).expr());
                    return built(c.type, null, r -> r + ".len = al_trim_chars_into(" + r + ".b, (" + v + ").b, (" + v + ").len, "
                        + p[0] + ", " + p[1] + ", " + (c.builtin != Builtin.TRIM_END ? 1 : 0) + ", "
                        + (c.builtin != Builtin.TRIM_START ? 1 : 0) + ");");
                }
                return built(c.type, null, r -> r + ".len = al_trim_into(" + r + ".b, (" + v + ").b, (" + v + ").len, "
                    + (c.builtin != Builtin.TRIM_END ? 1 : 0) + ", " + (c.builtin != Builtin.TRIM_START ? 1 : 0) + ");");
            }
            case FIXED, PAD_LEFT, PAD_RIGHT, PAD_CENTER, TO_BASE, REPEAT, VARIANT_NAME, TO_JSON, GROUP_DIGITS,
                 BASE64_ENCODE, HEX_ENCODE, URL_ENCODE, BASE64URL_ENCODE, FORMAT_DECIMAL, HTML_ESCAPE, CSV_FIELD,
                 BASE32_ENCODE, QUERY_SET, CONCAT -> { return formattedText(c); }
            case IS_INT, IS_FLOAT -> {
                String v = gen.lowerLvalue(args.get(0).expr());
                return gen.tmp(Type.BOOL, (c.builtin == Builtin.IS_INT ? "al_is_int((" : "al_is_float((") + v + ").b, (" + v + ").len)");
            }
            case SPLIT, WORDS -> {
                CGen.Into target = gen.takeInto();
                String v = gen.lowerLvalue(args.get(0).expr());
                boolean words = c.builtin == Builtin.WORDS;
                String[] p = words ? new String[] {"0", "0u"} : gen.pattern(args.get(1).expr());
                return built(c.type, target, r -> "(void)" + splitFn((Type.ListT) c.type) + "(&" + r + ", (" + v + ").b, (" + v + ").len, "
                    + p[0] + ", " + p[1] + ", " + (words ? 1 : 0) + ", 0, " + at + ");");
            }
            case IS_UTF8, CHAR_COUNT -> {
                String v = gen.lowerLvalue(args.get(0).expr());
                return c.builtin == Builtin.IS_UTF8 ? gen.tmp(Type.BOOL, "al_is_utf8((" + v + ").b, (" + v + ").len)")
                    : gen.tmp(Type.I64, "al_char_count((" + v + ").b, (" + v + ").len)");
            }
            case CHARS -> {
                CGen.Into target = gen.takeInto();
                String v = gen.lowerLvalue(args.get(0).expr());
                return built(c.type, target, r -> charsFn((Type.ListT) c.type) + "(&" + r + ", (" + v + ").b, (" + v + ").len, " + at + ");");
            }
            case PUSH_CHAR -> {
                Type st = args.get(0).expr().type;
                String place = gen.lower(args.get(0).expr());
                String cp = gen.position(args.get(1).expr());
                gen.emit("al_push_char((" + place + ").b, &(" + place + ").len, " + ((Type.Str) st).cap() + "u, " + cp + ", " + at + ");");
                return null;
            }
            case SLICE_CHARS -> {
                String v = gen.lowerLvalue(args.get(0).expr());
                String from = gen.position(args.get(1).expr());
                String to = gen.position(args.get(2).expr());
                return built(c.type, null, r -> r + ".len = al_slice_chars(" + r + ".b, (" + v + ").b, (" + v + ").len, " + from + ", " + to
                    + ", " + at + ");");
            }
            case SPLIT_CSV -> {
                CGen.Into target = gen.takeInto();
                String v = gen.lowerLvalue(args.get(0).expr());
                String sep = args.size() > 1 ? gen.tmp(Type.U8, gen.lower(args.get(1).expr())) : "(uint8_t)','";
                String r = gen.dest(c.type, target);
                csvFields((Type.ListT) c.type, r, v, sep, false, at);
                return r;
            }
            case TRY_SPLIT_CSV -> {
                Type.ListT lt = (Type.ListT) args.get(0).expr().type;
                String place = gen.lower(args.get(0).expr());
                String v = gen.lowerLvalue(args.get(1).expr());
                String sep = args.size() > 2 ? gen.tmp(Type.U8, gen.lower(args.get(2).expr())) : "(uint8_t)','";
                return csvFields(lt, "(" + place + ")", v, sep, true, at);
            }
            case TRY_SPLIT, TRY_WORDS -> {
                Type.ListT lt = (Type.ListT) args.get(0).expr().type;
                String place = gen.lower(args.get(0).expr());
                String v = gen.lowerLvalue(args.get(1).expr());
                boolean words = c.builtin == Builtin.TRY_WORDS;
                String[] p = words ? new String[] {"0", "0u"} : gen.pattern(args.get(2).expr());
                return gen.tmp(Type.BOOL, "(bool)" + splitFn(lt) + "(&(" + place + "), (" + v + ").b, (" + v + ").len, " + p[0] + ", "
                    + p[1] + ", " + (words ? 1 : 0) + ", 1, " + at + ")");
            }
            case JOIN -> {
                CGen.Into target = gen.takeInto();
                Type pt = args.get(0).expr().type;
                String parts = gen.lowerLvalue(args.get(0).expr());
                String[] p = gen.pattern(args.get(1).expr());
                return built(c.type, target, r -> joinFn((Type.Str) c.type, pt) + "(&" + r + ", &(" + parts + "), " + p[0] + ", " + p[1] + ", "
                    + at + ");");
            }
            case REPLACE -> {
                CGen.Into target = gen.takeInto();
                String v = gen.lowerLvalue(args.get(0).expr());
                String[] f = gen.pattern(args.get(1).expr());
                String[] t = gen.pattern(args.get(2).expr());
                return built(c.type, target, r -> r + ".len = al_replace_into(" + r + ".b, " + ((Type.Str) c.type).cap() + "u, (" + v + ").b, ("
                    + v + ").len, " + f[0] + ", " + f[1] + ", " + t[0] + ", " + t[1] + ", " + at + ");");
            }
            case HASH -> {
                Expr x = args.get(0).expr();
                String v = gen.lowerLvalue(x);
                String data = x.type instanceof Type.Str ? "(" + v + ").b" : "(" + v + ").v";
                String n = x.type instanceof Type.ArrayT a ? a.len() + "u" : "(" + v + ").len";
                return gen.tmp(Type.U64, "al_fnv1a(" + data + ", " + n + ")");
            }
            case STRIP_PREFIX, STRIP_SUFFIX -> {
                String v = gen.lowerLvalue(args.get(0).expr());
                String[] p = gen.pattern(args.get(1).expr());
                return built(c.type, null, r -> r + ".len = al_strip_into(" + r + ".b, (" + v + ").b, (" + v + ").len, " + p[0] + ", " + p[1]
                    + ", " + (c.builtin == Builtin.STRIP_PREFIX ? 1 : 0) + ");");
            }
            case PARSE_VARIANT -> {
                String v = gen.lowerLvalue(args.get(0).expr());
                Type et = ((Type.EnumT) c.type).decl().variants.get(1).payload.get(0);
                String r = gen.tmp(et, "{0}");
                String ok = gen.fresh();
                gen.emit("int " + ok + " = 0;");
                for (Variant var : ((Type.EnumT) et).decl().variants) {
                    gen.open("if (!" + ok + " && al_json_name_is((" + v + ").b, (" + v + ").len, " + CGen.cString(CGen.utf8(var.name)) + ")) {");
                    gen.emit(r + ".tag = " + var.index + "u;");
                    gen.emit(ok + " = 1;");
                    gen.close("}");
                }
                return optionValue(c.type, ok, r);
            }
            case FROM_JSON -> {
                String v = gen.lowerLvalue(args.get(0).expr());
                Type t = ((Type.EnumT) c.type).decl().variants.get(1).payload.get(0);
                String fn = gen.jsonFn(t);
                String r = gen.tmp(t, gen.zeroInit(t));
                String ok = gen.fresh();
                gen.emit("int " + ok + ";");
                gen.open("{");
                gen.emit("al_json al_j;");
                gen.emit("al_j.s = (" + v + ").b;");
                gen.emit("al_j.n = (" + v + ").len;");
                gen.emit("al_j.pos = 0;");
                gen.emit(ok + " = " + fn + "(&al_j, &" + r + ") && al_json_end(&al_j);");
                gen.close("}");
                return optionValue(c.type, ok, r);
            }
            case RE_MATCH, RE_FIND -> {
                String v = gen.lowerLvalue(args.get(0).expr());
                String p = gen.lowerLvalue(args.get(1).expr());
                String pos = args.size() == 3 ? gen.position(args.get(2).expr()) : null;
                String re = REGEX_STATE, from = gen.fresh(), to = gen.fresh(), ok = gen.fresh();
                gen.emit("uint32_t " + from + " = 0, " + to + " = 0;");
                gen.emit("int " + ok + ";");
                gen.open("{");
                compileRegex(c, re, p, at);
                String begin = pos == null ? "0u" : "al_pos_at_most(" + pos + ", (" + v + ").len, \"re_find start\", " + at + ")";
                gen.emit(ok + " = al_re_run(&" + re + ", (" + v + ").b, (" + v + ").len, " + (c.builtin == Builtin.RE_MATCH ? 1 : 0) + ", "
                    + begin + ", -1, &" + from + ", &" + to + ");");
                backtracked(c, re, at);
                gen.close("}");
                if (c.builtin == Builtin.RE_MATCH) return gen.tmp(Type.BOOL, "(" + ok + " != 0)");
                Type pair = ((Type.EnumT) c.type).decl().variants.get(1).payload.get(0);
                String r = gen.tmp(pair, "{0}");
                gen.emit(r + ".e0 = (int64_t)" + from + ";");
                gen.emit(r + ".e1 = (int64_t)" + to + ";");
                return optionValue(c.type, ok + " != 0", r);
            }
            case RE_GROUP -> {
                String p = gen.lowerLvalue(args.get(0).expr());
                String name = gen.lowerLvalue(args.get(1).expr());
                String re = REGEX_STATE;
                String g = gen.tmp(Type.I64, "0");
                gen.open("{");
                compileRegex(c, re, p, at);
                gen.emit(g + " = (int64_t)al_re_group(&" + re + ", (" + name + ").b, (" + name + ").len);");
                gen.trapIf(g + " < 0", "R0013", at, CGen.puts("re_group() pattern has no group named \""),
                    "al_put(&al_e, (const char *)(" + name + ").b, (" + name + ").len);", CGen.puts("\""));
                gen.close("}");
                return g;
            }
            case RE_CAPTURES -> {
                String v = gen.lowerLvalue(args.get(0).expr());
                String p = gen.lowerLvalue(args.get(1).expr());
                String pos = args.size() == 3 ? gen.position(args.get(2).expr()) : null;
                Type.ListT lt = (Type.ListT) ((Type.EnumT) c.type).decl().variants.get(1).payload.get(0);
                int k = ((Type.Str) lt.elem()).cap();
                String re = REGEX_STATE, from = gen.fresh(), to = gen.fresh(), caps = gen.fresh(), buf = gen.fresh(), g = gen.fresh();
                String r = gen.tmp(lt, "{0}");
                String ok = gen.tmp(Type.BOOL, "0");
                gen.open("{");
                compileRegex(c, re, p, at);
                // Static, as the regex state is: the capture slots of every thread are too large for the stack.
                gen.emit("static uint32_t " + buf + "[AL_RE_CAPS_WORDS(" + alang.interp.Regex.captureSlots(lt.cap()) + ")];");
                gen.emit("uint32_t " + from + " = 0, " + to + " = 0, *" + caps + " = NULL, " + g + ";");
                String begin = pos == null ? "0u" : "al_pos_at_most(" + pos + ", (" + v + ").len, \"re_captures start\", " + at + ")";
                gen.emit(from + " = " + begin + ";");
                gen.trapIf(re + ".groups + 1 > " + lt.cap(), "R0004", at, CGen.puts("re_captures makes "),
                    "al_fmt_u64(&al_e, (uint64_t)" + re + ".groups + 1u);", CGen.puts(" pieces, the match and its "),
                    "al_fmt_u64(&al_e, (uint64_t)" + re + ".groups);", CGen.puts(" group(s), more than the capacity of " + lt));
                gen.emit(ok + " = al_re_captures(&" + re + ", (" + v + ").b, (" + v + ").len, " + from + ", " + buf + ", &" + from + ", &" + to
                    + ", &" + caps + ") != 0;");
                backtracked(c, re, at);
                gen.open("if (" + ok + ") {");
                gen.open("for (" + g + " = 0; " + g + " <= (uint32_t)" + re + ".groups; " + g + "++) {");
                gen.emit("uint32_t al_a = " + g + " == 0 ? " + from + " : " + caps + "[2 * (" + g + " - 1)];");
                gen.emit("uint32_t al_b = " + g + " == 0 ? " + to + " : " + caps + "[2 * (" + g + " - 1) + 1];");
                gen.emit("if (al_a == UINT32_MAX || al_b == UINT32_MAX || al_b < al_a) al_a = al_b = 0;");
                gen.emit("if (al_b - al_a > " + k + "u) al_named_piece_trap(\"re_captures\", al_b - al_a, " + k + "u, " + at + ");");
                gen.emit(r + ".v[" + r + ".len].len = al_copy_bytes(" + r + ".v[" + r + ".len].b, (" + v + ").b + al_a, al_b - al_a);");
                gen.emit(r + ".len++;");
                gen.close("}");
                gen.close("}");
                gen.close("}");
                return optionValue(c.type, ok, r);
            }
            case RE_REPLACE, RE_SPLIT -> {
                CGen.Into target = gen.takeInto();
                String v = gen.lowerLvalue(args.get(0).expr());
                String p = gen.lowerLvalue(args.get(1).expr());
                String[] t = c.builtin == Builtin.RE_REPLACE ? gen.pattern(args.get(2).expr()) : null;
                String r = gen.dest(c.type, target);
                String re = REGEX_STATE, pos = gen.fresh(), from = gen.fresh(), end = gen.fresh(), noEmpty = gen.fresh(), found = gen.fresh();
                String need = gen.fresh();
                gen.open("{");
                compileRegex(c, re, p, at);
                gen.emit("uint32_t " + pos + " = 0, " + from + " = 0, " + end + " = 0;");
                gen.emit("int64_t " + noEmpty + " = -1;");
                gen.emit("uint64_t " + need + " = 0;");
                gen.emit("int " + found + ";");
                gen.emit("(void)" + need + ";");
                if (t == null) gen.emit(r + ".len = 0;");
                gen.open("for (;;) {");
                gen.emit(found + " = al_re_run(&" + re + ", (" + v + ").b, (" + v + ").len, 0, " + pos + ", " + noEmpty + ", &" + from
                    + ", &" + end + ");");
                backtracked(c, re, at);
                gen.emit("if (!" + found + ") " + from + " = (" + v + ").len;");
                if (t == null) {
                    pushPiece(c, (Type.ListT) c.type, r, v, pos, from, at);
                } else {
                    int cap = ((Type.Str) c.type).cap();
                    gen.emit("al_put_counted(" + r + ".b, " + cap + "u, &" + need + ", (" + v + ").b + " + pos + ", " + from + " - " + pos + ");");
                    gen.emit("if (" + found + ") al_put_counted(" + r + ".b, " + cap + "u, &" + need + ", " + t[0] + ", " + t[1] + ");");
                }
                gen.emit("if (!" + found + ") break;");
                gen.emit(noEmpty + " = " + from + " == " + end + " ? (int64_t)" + end + " : -1;");
                gen.emit(pos + " = " + end + ";");
                gen.close("}");
                if (t != null) {
                    int cap = ((Type.Str) c.type).cap();
                    gen.emit("if (" + need + " > " + cap + "u) al_need_trap(\"re_replace\", " + need + ", " + cap + "u, " + at + ");");
                    gen.emit(r + ".len = (uint32_t)" + need + ";");
                }
                gen.close("}");
                return r;
            }
            case SPLIT_ONCE, RSPLIT_ONCE -> {
                String v = gen.lowerLvalue(args.get(0).expr());
                String[] p = gen.pattern(args.get(1).expr());
                if (args.get(1).expr().type instanceof Type.Str) {
                    gen.emit("if (" + p[1] + " == 0) AL_TRAP(\"R0013\", \"" + c.builtin.name + " separator is empty\", " + at + ");");
                }
                String found = gen.tmp(Type.I64, c.builtin == Builtin.SPLIT_ONCE
                    ? "al_find_bytes((" + v + ").b, (" + v + ").len, " + p[0] + ", " + p[1] + ", 0)"
                    : "al_find_last_bytes((" + v + ").b, (" + v + ").len, " + p[0] + ", " + p[1] + ")");
                Type pair = ((Type.EnumT) c.type).decl().variants.get(1).payload.get(0);
                String r = gen.tmp(pair, "{0}");
                gen.open("if (" + found + " >= 0) {");
                List<Type> pieces = ((Type.TupleT) pair).elems();
                gen.emit("al_split_once_into(" + r + ".e0.b, &" + r + ".e0.len, " + ((Type.Str) pieces.get(0)).cap() + "u, " + r
                    + ".e1.b, &" + r + ".e1.len, " + ((Type.Str) pieces.get(1)).cap() + "u, (" + v + ").b, (" + v + ").len, (uint32_t)"
                    + found + ", " + p[1] + ");");
                gen.close("}");
                return optionValue(c.type, found + " >= 0", r);
            }
            case BASE64_DECODE, HEX_DECODE, URL_DECODE -> {
                String v = gen.lowerLvalue(args.get(0).expr());
                Type st = ((Type.EnumT) c.type).decl().variants.get(1).payload.get(0);
                String r = gen.tmp(st, "{0}");
                String fn = c.builtin == Builtin.BASE64_DECODE ? "al_b64_decode" : c.builtin == Builtin.HEX_DECODE ? "al_hex_decode"
                    : "al_url_decode";
                String ok = gen.tmp(Type.BOOL, fn + "(" + r + ".b, &" + r + ".len, (" + v + ").b, (" + v + ").len)");
                return optionValue(c.type, ok, r);
            }
            case SHA256 -> {
                String[] d = gen.bytesOf(args.get(0).expr());
                String r = gen.tmp(c.type, "{0}");
                gen.emit("al_sha256_hex(" + r + ".b, " + d[0] + ", " + d[1] + ");");
                gen.emit(r + ".len = 64u;");
                return r;
            }
            case CRC32 -> {
                String[] d = gen.bytesOf(args.get(0).expr());
                return gen.tmp(Type.U32, "al_crc32(" + d[0] + ", " + d[1] + ")");
            }
            case EQ_IGNORE_CASE -> {
                String a = gen.lowerLvalue(args.get(0).expr());
                String b = gen.lowerLvalue(args.get(1).expr());
                return gen.tmp(Type.BOOL, "al_eq_ignore_case((" + a + ").b, (" + a + ").len, (" + b + ").b, (" + b + ").len)");
            }
            case CAPITALIZE -> {
                String v = gen.lowerLvalue(args.get(0).expr());
                return built(c.type, null, r -> r + ".len = al_case_into(" + r + ".b, (" + v + ").b, (" + v + ").len, 2);");
            }
            case PARSE_DECIMAL -> {
                String v = gen.lowerLvalue(args.get(0).expr());
                String d = gen.places(c, args.get(1).expr(), at);
                String out = gen.fresh();
                gen.emit("int64_t " + out + " = 0;");
                String ok = gen.tmp(Type.BOOL, "al_parse_decimal((" + v + ").b, (" + v + ").len, " + d + ", &" + out + ") != 0");
                return optionValue(c.type, ok, out);
            }
            case URL_SCHEME, URL_HOST, URL_PATH, QUERY_GET, JSON_GET, BASE64URL_DECODE -> {
                String v = gen.lowerLvalue(args.get(0).expr());
                Type st = ((Type.EnumT) c.type).decl().variants.get(1).payload.get(0);
                String k = args.size() > 1 ? gen.lowerLvalue(args.get(1).expr()) : null;
                String r = gen.tmp(st, "{0}");
                String call = switch (c.builtin) {
                    case URL_SCHEME, URL_HOST, URL_PATH -> "al_url_part(" + r + ".b, &" + r + ".len, (" + v + ").b, (" + v + ").len, "
                        + (c.builtin == Builtin.URL_SCHEME ? 0 : c.builtin == Builtin.URL_HOST ? 1 : 2) + ")";
                    case QUERY_GET -> "al_query_get(" + r + ".b, &" + r + ".len, (" + v + ").b, (" + v + ").len, (" + k + ").b, (" + k + ").len)";
                    case JSON_GET -> "al_json_get(" + r + ".b, &" + r + ".len, (" + v + ").b, (" + v + ").len, (" + k + ").b, (" + k + ").len)";
                    default -> "al_b64url_decode(" + r + ".b, &" + r + ".len, (" + v + ").b, (" + v + ").len)";
                };
                String ok = gen.tmp(Type.BOOL, call + " != 0");
                return optionValue(c.type, ok, r);
            }
            case URL_PORT -> { return i64FromText(c); }
            case TRUNCATE -> {
                String v = gen.lowerLvalue(args.get(0).expr());
                Type mt = args.get(1).expr().type;
                String max = gen.tmp(mt, gen.lower(args.get(1).expr()));
                String[] suffix = args.size() > 2 ? CGen.strPattern(gen.lowerLvalue(args.get(2).expr())) : new String[] {"(const uint8_t *)\"\"", "0u"};
                boolean signed = Type.kind(mt).signed;
                // Without a suffix, an unsigned max is never too small, and C compilers reject a comparison that is always false.
                boolean noSuffix = args.size() < 3;
                String big = signed ? "(int64_t)(" + max + ") < " + (noSuffix ? "0" : "(int64_t)" + suffix[1])
                    : noSuffix ? "0" : "(uint64_t)(" + max + ") < (uint64_t)" + suffix[1];
                gen.trapIf(big, "R0013", at, CGen.puts("truncate() needs at least len(suffix), "),
                    "al_fmt_u64(&al_e, (uint64_t)" + suffix[1] + ");", CGen.puts(", bytes, found "), gen.fmtStmt(mt, "&al_e", max, "0"));
                String r = gen.tmp(c.type, "{0}");
                String fits = signed ? "(int64_t)(" + v + ").len <= (int64_t)(" + max + ")" : "(uint64_t)(" + v + ").len <= (uint64_t)(" + max + ")";
                gen.open("if (" + fits + ") {");
                gen.emit(r + ".len = al_copy_bytes(" + r + ".b, (" + v + ").b, (" + v + ").len);");
                gen.close("} else {");
                gen.indent++;
                gen.emit(r + ".len = al_truncate_keep((" + v + ").b, (uint64_t)(" + max + "), " + suffix[1] + ");");
                gen.emit("(void)al_copy_bytes(" + r + ".b, (" + v + ").b, " + r + ".len);");
                gen.emit(r + ".len += al_copy_bytes(" + r + ".b + " + r + ".len, " + suffix[0] + ", " + suffix[1] + ");");
                gen.close("}");
                return r;
            }
            case COLLAPSE_SPACE, HTML_UNESCAPE -> {
                String v = gen.lowerLvalue(args.get(0).expr());
                String r = gen.tmp(c.type, "{0}");
                gen.emit(r + ".len = al_" + c.builtin.name + "(" + r + ".b, (" + v + ").b, (" + v + ").len);");
                return r;
            }
            case SHA1, SHA512 -> {
                String[] d = gen.bytesOf(args.get(0).expr());
                int n = c.builtin == Builtin.SHA1 ? 40 : 128;
                String r = gen.tmp(c.type, "{0}");
                gen.emit("al_sha_hex(" + r + ".b, " + d[0] + ", " + d[1] + ", " + (n == 40 ? 0 : 1) + ");");
                gen.emit(r + ".len = " + n + "u;");
                return r;
            }
            case BASE32_DECODE, URL_JOIN -> {
                String v = gen.lowerLvalue(args.get(0).expr());
                String w = args.size() > 1 ? gen.lowerLvalue(args.get(1).expr()) : null;
                Type st = ((Type.EnumT) c.type).decl().variants.get(1).payload.get(0);
                String r = gen.tmp(st, "{0}");
                String call;
                if (c.builtin == Builtin.BASE32_DECODE) {
                    call = "al_b32_decode(" + r + ".b, &" + r + ".len, (" + v + ").b, (" + v + ").len)";
                } else {
                    String scratch = gen.tmp(st, "{0}");
                    call = "al_url_join(" + r + ".b, &" + r + ".len, " + scratch + ".b, (" + v + ").b, (" + v + ").len, (" + w + ").b, ("
                        + w + ").len)";
                }
                String ok = gen.tmp(Type.BOOL, call + " != 0");
                return optionValue(c.type, ok, r);
            }
            case IS_IP, IS_PUBLIC_IP, IS_UUID -> {
                String v = gen.lowerLvalue(args.get(0).expr());
                if (c.builtin == Builtin.IS_IP) {
                    String a = gen.fresh();
                    gen.emit("uint8_t " + a + "[16];");
                    return gen.tmp(Type.BOOL, "al_ip_parse((" + v + ").b, (" + v + ").len, " + a + ") != 0");
                }
                return gen.tmp(Type.BOOL, (c.builtin == Builtin.IS_PUBLIC_IP ? "al_is_public_ip((" : "al_is_uuid((") + v + ").b, (" + v + ").len)");
            }
            case CIDR_CONTAINS -> {
                String net = gen.lowerLvalue(args.get(0).expr());
                String ip = gen.lowerLvalue(args.get(1).expr());
                String a = gen.fresh();
                gen.emit("uint8_t " + a + "[17];");
                trapIf("!al_cidr_parse((" + net + ").b, (" + net + ").len, " + a + ")",
                    "cidr_contains() needs a network such as 10.0.0.0/8 or fd00::/8", at);
                return gen.tmp(Type.BOOL, "al_cidr_contains(" + a + ", (" + ip + ").b, (" + ip + ").len)");
            }
            case GLOB_MATCH -> {
                String s = gen.lowerLvalue(args.get(0).expr());
                String p = gen.lowerLvalue(args.get(1).expr());
                String r = gen.tmp(Type.BOOL, "0");
                gen.open("{");
                gen.emit("al_glob al_g;");
                gen.emit("const char *al_why = al_glob_compile(&al_g, (" + p + ").b, (" + p + ").len);");
                gen.trapIf("al_why != 0", "R0013", at, CGen.puts("glob_match() pattern is not valid: "), "al_puts_c(&al_e, al_why);");
                gen.emit(r + " = al_glob_match(&al_g, (" + s + ").b, (" + s + ").len);");
                gen.close("}");
                return r;
            }
            case EDIT_DISTANCE -> {
                Expr x = args.get(0).expr();
                Expr y = args.get(1).expr();
                String a = gen.lowerLvalue(x);
                String b = gen.lowerLvalue(y);
                int ca = Type.capacity(x.type);
                int cb = Type.capacity(y.type);
                // The row of the table runs along the text of the smaller capacity: the distance is the same either way.
                if (ca < cb) {
                    String t = a;
                    a = b;
                    b = t;
                }
                String r = gen.tmp(Type.I64, "0");
                gen.open("{");
                gen.emit("uint32_t al_row[" + (Math.min(ca, cb) + 1) + "];");
                gen.emit(r + " = al_edit_distance((" + a + ").b, (" + a + ").len, (" + b + ").b, (" + b + ").len, al_row);");
                gen.close("}");
                return r;
            }
            case UUID_V5 -> {
                String ns = gen.lowerLvalue(args.get(0).expr());
                String[] d = gen.bytesOf(args.get(1).expr());
                trapIf("!al_is_uuid((" + ns + ").b, (" + ns + ").len)", "uuid_v5() needs a UUID as its namespace", at);
                String r = gen.tmp(c.type, "{0}");
                gen.emit("al_uuid_v5(" + r + ".b, (" + ns + ").b, " + d[0] + ", " + d[1] + ");");
                gen.emit(r + ".len = 36u;");
                return r;
            }
            case JSON_LEN -> {
                Expr text = args.get(0).expr();
                String v = gen.lowerLvalue(text);
                String k = gen.lowerLvalue(args.get(1).expr());
                String tok = gen.tmp(text.type, "{0}");
                String out = gen.fresh();
                gen.emit("int64_t " + out + " = 0;");
                String ok = gen.tmp(Type.BOOL, "al_json_len(" + tok + ".b, (" + v + ").b, (" + v + ").len, (" + k + ").b, (" + k + ").len, &"
                    + out + ") != 0");
                return optionValue(c.type, ok, out);
            }
            case JSON_KEYS -> {
                Expr text = args.get(0).expr();
                String v = gen.lowerLvalue(text);
                String k = gen.lowerLvalue(args.get(1).expr());
                Type.ListT lt = (Type.ListT) ((Type.EnumT) c.type).decl().variants.get(1).payload.get(0);
                int kcap = ((Type.Str) lt.elem()).cap();
                String tok = gen.tmp(text.type, "{0}");
                String r = gen.tmp(lt, "{0}");
                String where = gen.fresh();
                gen.emit("uint32_t " + where + " = 0;");
                String ok = gen.tmp(Type.BOOL, "al_json_at(" + tok + ".b, (" + v + ").b, (" + v + ").len, (" + k + ").b, (" + k + ").len, &"
                    + where + ") != 0 && (" + v + ").b[" + where + "] == '{'");
                gen.open("if (" + ok + ") {");
                gen.emit("uint32_t al_i = al_jws((" + v + ").b, (" + v + ").len, " + where + " + 1u), al_j;");
                gen.emit(gen.ct(lt.elem()) + " al_k;");
                gen.open("while ((" + v + ").b[al_i] != '}') {");
                gen.emit("if (al_json_next_key((" + v + ").b, (" + v + ").len, &al_i, al_k.b, &al_k.len, " + kcap + "u) < 0) {");
                gen.emit("    " + ok + " = 0;");
                gen.emit("    break;");
                gen.emit("}");
                gen.emit("for (al_j = 0; al_j < " + r + ".len && !al_eq_bytes(" + r + ".v[al_j].b, " + r + ".v[al_j].len, al_k.b, al_k.len); "
                    + "al_j++) {}");
                gen.emit("if (al_j < " + r + ".len || " + r + ".len >= " + lt.cap() + "u) {");
                gen.emit("    " + ok + " = 0;");
                gen.emit("    break;");
                gen.emit("}");
                gen.emit(r + ".v[" + r + ".len++] = al_k;");
                gen.close("}");
                gen.close("}");
                return optionValue(c.type, ok, r);
            }
            default -> throw new IllegalStateException(c.builtin.name);
        }
    }

    /** The C of a call of a date builtin. */
    private String dateBuiltin(Call c) {
        List<Arg> args = c.args;
        String at = gen.loc(c.span);
        switch (c.builtin) {
            case FORMAT_DURATION -> { return formattedText(c); }
            case DAYS_FROM_DATE -> {
                String y = gen.tmp(Type.I64, gen.lower(args.get(0).expr()));
                String m = gen.tmp(Type.I64, gen.lower(args.get(1).expr()));
                String d = gen.tmp(Type.I64, gen.lower(args.get(2).expr()));
                return gen.tmp(Type.I64, "al_days_from_date(" + y + ", " + m + ", " + d + ", " + at + ")");
            }
            case DATE_FROM_DAYS -> {
                String z = gen.tmp(Type.I64, gen.lower(args.get(0).expr()));
                return built(c.type, null, r -> "al_date_from_days(" + z + ", &" + r + ".e0, &" + r + ".e1, &" + r + ".e2, " + at + ");");
            }
            case WEEKDAY -> {
                return gen.tmp(Type.I64, "al_weekday(" + gen.lower(args.get(0).expr()) + ")");
            }
            case PARSE_DATE -> {
                String v = gen.lowerLvalue(args.get(0).expr());
                String d = gen.fresh(), ok = gen.fresh();
                gen.emit("int64_t " + d + " = 0;");
                gen.emit("int " + ok + " = al_parse_date((" + v + ").b, (" + v + ").len, &" + d + ");");
                return optionValue(c.type, ok, d);
            }
            case IS_LEAP_YEAR -> {
                return gen.tmp(Type.BOOL, "al_is_leap_year(" + gen.lower(args.get(0).expr()) + ") != 0");
            }
            case DAYS_IN_MONTH, ADD_MONTHS -> {
                String a = gen.tmp(Type.I64, gen.lower(args.get(0).expr()));
                String b = gen.tmp(Type.I64, gen.lower(args.get(1).expr()));
                return gen.tmp(Type.I64, "al_" + c.builtin.name + "(" + a + ", " + b + ", " + at + ")");
            }
            case FORMAT_DATETIME -> {
                if (args.size() == 1) return formatDate(c, at);
                String t = gen.tmp(Type.I64, gen.lower(args.get(0).expr()));
                String zone = gen.lowerLvalue(args.get(1).expr());
                return built(c.type, null, r -> r + ".len = al_tz_format(" + r + ".b, " + t + ", (" + zone + ").b, (" + zone + ").len, " + at
                    + ");");
            }
            case UTC_OFFSET, FROM_LOCAL -> {
                String t = gen.tmp(Type.I64, gen.lower(args.get(0).expr()));
                String zone = gen.lowerLvalue(args.get(1).expr());
                gen.emit("al_tz_range(" + t + ", \"" + c.name + "\", " + at + ");");
                String z = gen.tmp(Type.I64, "al_tz_find((" + zone + ").b, (" + zone + ").len)");
                String r = gen.tmp(Type.I64, "0");
                gen.emit("if (" + z + " >= 0) " + r + " = al_tz_" + (c.builtin == Builtin.UTC_OFFSET ? "offset" : "from_local") + "((int)" + z
                    + ", " + t + ");");
                return optionValue(c.type, z + " >= 0", r);
            }
            case FORMAT_DATE -> {
                return formatDate(c, at);
            }
            case PARSE_DATETIME -> {
                String v = gen.lowerLvalue(args.get(0).expr());
                String t = gen.fresh();
                gen.emit("int64_t " + t + " = 0;");
                String ok = gen.tmp(Type.BOOL, "al_parse_datetime((" + v + ").b, (" + v + ").len, &" + t + ") != 0");
                return optionValue(c.type, ok, t);
            }
            case PARSE_TIME -> { return i64FromText(c); }
            case DAY_OF_YEAR -> { return gen.tmp(Type.I64, "al_day_of_year(" + gen.lower(args.get(0).expr()) + ", " + at + ")"); }
            case ISO_WEEK -> {
                String z = gen.tmp(Type.I64, gen.lower(args.get(0).expr()));
                String r = gen.tmp(c.type, "{0}");
                gen.emit("al_iso_week(" + z + ", &" + r + ".e0, &" + r + ".e1, " + at + ");");
                return r;
            }
            case PARSE_DURATION -> {
                String v = gen.lowerLvalue(args.get(0).expr());
                String out = gen.fresh();
                gen.emit("int64_t " + out + " = 0;");
                String ok = gen.tmp(Type.BOOL, "al_parse_duration((" + v + ").b, (" + v + ").len, &" + out + ") != 0");
                return optionValue(c.type, ok, out);
            }
            case FORMAT_TIME -> {
                String t = gen.tmp(Type.I64, gen.lower(args.get(0).expr()));
                gen.rangeTrap(t + " < 0 || " + t + " >= 86400", "format_time() needs 0 to 86399 seconds, found ", Type.I64, t, at);
                String r = gen.tmp(c.type, "{0}");
                gen.emit("al_format_time(" + r + ".b, " + t + ");");
                gen.emit(r + ".len = 8u;");
                return r;
            }
            default -> throw new IllegalStateException(c.builtin.name);
        }
    }

    /** The C of a call of a collection builtin. */
    private String collectionBuiltin(Call c) {
        List<Arg> args = c.args;
        String at = gen.loc(c.span);
        switch (c.builtin) {
            case PUSH_FRONT -> {
                Type.DequeT d = (Type.DequeT) args.get(0).expr().type;
                String place = gen.lower(args.get(0).expr());
                String vt = element(c, 1, d.elem());
                int cap = d.cap();
                full(place, cap, "push_front to a full deque", at);
                gen.emit("(" + place + ").head = ((" + place + ").head + " + (cap - 1) + "u) % " + cap + "u;");
                gen.emit("(" + place + ").v[(" + place + ").head] = " + vt + ";");
                gen.emit("(" + place + ").len++;");
                return null;
            }
            case ANY, ALL, COUNT_IF, FIND_INDEX -> {
                Expr xs = args.get(0).expr();
                String h = gen.lowerLvalue(xs);
                String n = CGen.lenOf(xs.type, h);
                String result = gen.tmp(c.type, switch (c.builtin) {
                    case ANY -> "false";
                    case ALL -> "true";
                    case FIND_INDEX -> "-1";
                    default -> "0";
                });
                String i = gen.fresh();
                String yes = fnArgCall(c, "(" + h + ").v[" + i + "]");
                gen.openLoop(i, "for (" + i + " = 0; " + i + " < " + n + "; " + i + "++) {");
                switch (c.builtin) {
                    case ANY -> gen.emit("if (" + yes + ") { " + result + " = true; break; }");
                    case ALL -> gen.emit("if (!" + yes + ") { " + result + " = false; break; }");
                    case FIND_INDEX -> gen.emit("if (" + yes + ") { " + result + " = (int64_t)" + i + "; break; }");
                    default -> gen.emit("if (" + yes + ") " + result + "++;");
                }
                gen.close(2);
                return result;
            }
            case RETAIN -> {
                compactInPlace(args.get(0).expr(), (sp, w, i) -> fnArgCall(c, sp + "->v[" + i + "]"));
                return null;
            }
            case HEAP_PUSH -> {
                // Sift up, as the interpreter does: swap with the parent while it comes after the element.
                Type t = args.get(0).expr().type;
                Type elem = Type.elementOf(t);
                String place = gen.lower(args.get(0).expr());
                String vt = element(c, 1, elem);
                String sp = gen.fresh(), i = gen.fresh(), p = gen.fresh(), w = gen.fresh();
                full(place, Type.capacity(t), "push to a full list", at);
                gen.open("{");
                gen.emit(gen.ct(t) + " *" + sp + " = &(" + place + ");");
                gen.emit("uint32_t " + i + " = " + sp + "->len++, " + p + ";");
                gen.emit(sp + "->v[" + i + "] = " + vt + ";");
                gen.open("while (" + i + " > 0u) {");
                gen.emit(p + " = (" + i + " - 1u) / 2u;");
                gen.emit("if (!(" + heapBefore(c, elem, sp + "->v[" + i + "]", sp + "->v[" + p + "]") + ")) break;");
                exchange(elem, w, sp + "->v[" + i + "]", sp + "->v[" + p + "]");
                gen.emit(i + " = " + p + ";");
                gen.close(2);
                return null;
            }
            case HEAP_POP -> {
                // Take the top, move the last element there and sift it down, as the interpreter does.
                Type t = args.get(0).expr().type;
                Type elem = Type.elementOf(t);
                String place = gen.lower(args.get(0).expr());
                gen.emit("if ((" + place + ").len == 0) AL_TRAP(\"R0012\", \"pop from an empty list\", " + at + ");");
                String top = gen.tmp(elem, "(" + place + ").v[0]");
                String sp = gen.fresh(), i = gen.fresh(), ch = gen.fresh(), w = gen.fresh();
                gen.open("{");
                gen.emit(gen.ct(t) + " *" + sp + " = &(" + place + ");");
                gen.emit("uint32_t " + i + " = 0u, " + ch + ";");
                gen.emit(sp + "->len--;");
                gen.emit(sp + "->v[0] = " + sp + "->v[" + sp + "->len];");
                gen.open("for (;;) {");
                gen.emit(ch + " = 2u * " + i + " + 1u;");
                gen.emit("if (" + ch + " >= " + sp + "->len) break;");
                gen.emit("if (" + ch + " + 1u < " + sp + "->len && " + heapBefore(c, elem, sp + "->v[" + ch + " + 1u]", sp + "->v[" + ch + "]")
                    + ") " + ch + "++;");
                gen.emit("if (!(" + heapBefore(c, elem, sp + "->v[" + ch + "]", sp + "->v[" + i + "]") + ")) break;");
                exchange(elem, w, sp + "->v[" + i + "]", sp + "->v[" + ch + "]");
                gen.emit(i + " = " + ch + ";");
                gen.close(2);
                return top;
            }
            case SORT_BY, SORT_BY_KEY -> {
                // A binary insertion sort, as the interpreter's: before is called with the same elements in the same order;
                // sort_by_key calls key(x) once per element and key(v[mid]) at each probe.
                Type t = args.get(0).expr().type;
                Type elem = Type.elementOf(t);
                Type key = c.builtin == Builtin.SORT_BY_KEY ? c.fnArgResult() : null;
                String place = gen.lower(args.get(0).expr());
                String sp = gen.fresh(), n = gen.fresh(), i = gen.fresh(), lo = gen.fresh(), hi = gen.fresh(), mid = gen.fresh(), x = gen.fresh();
                String kx = key != null ? gen.fresh() : null;
                String km = key != null ? gen.fresh() : null;
                gen.open("{");
                gen.emit(gen.ct(t) + " *" + sp + " = &(" + place + ");");
                gen.emit("uint32_t " + n + " = " + (t instanceof Type.ArrayT arr ? arr.len() + "u" : sp + "->len") + ", " + i + ", "
                    + lo + ", " + hi + ", " + mid + ";");
                gen.open("for (" + i + " = 1; " + i + " < " + n + "; " + i + "++) {");
                gen.emit(gen.ct(elem) + " " + x + " = " + sp + "->v[" + i + "];");
                if (key != null) gen.emit(gen.ct(key) + " " + kx + " = " + fnArgCall(c, x) + ";");
                gen.emit(lo + " = 0;");
                gen.emit(hi + " = " + i + ";");
                gen.open("while (" + lo + " < " + hi + ") {");
                gen.emit(mid + " = " + lo + " + (" + hi + " - " + lo + ") / 2u;");
                if (key != null) {
                    gen.open("{");
                    gen.emit(gen.ct(key) + " " + km + " = " + fnArgCall(c, sp + "->v[" + mid + "]") + ";");
                    gen.emit("if (" + gen.cmpExpr(key, kx, km) + " < 0) " + hi + " = " + mid + ";");
                } else {
                    gen.emit("if (" + fnArgCall(c, x, sp + "->v[" + mid + "]") + ") " + hi + " = " + mid + ";");
                }
                gen.emit("else " + lo + " = " + mid + " + 1u;");
                if (key != null) gen.close("}");
                gen.close("}");
                gen.open("if (" + lo + " < " + i + ") {");
                gen.emit("uint32_t " + mid + "2;");
                gen.emit("for (" + mid + "2 = " + i + "; " + mid + "2 > " + lo + "; " + mid + "2--) " + sp + "->v[" + mid + "2] = "
                    + sp + "->v[" + mid + "2 - 1];");
                gen.emit(sp + "->v[" + lo + "] = " + x + ";");
                gen.close(3);
                return null;
            }
            case MIN_INDEX, MAX_INDEX -> { return minOrMax(c); }
            case PREFIX_SUMS -> { return sumOrProduct(c); }
            case SORT, REVERSE -> {
                Type t = args.get(0).expr().type;
                String place = gen.lower(args.get(0).expr());
                String base = elems(t, place);
                String n = CGen.lenOf(t, place);
                String size = "sizeof " + base + "[0]";
                if (c.builtin == Builtin.REVERSE) gen.emit("al_reverse(" + base + ", " + n + ", " + size + ");");
                else gen.emit("al_heapsort(" + base + ", " + n + ", " + size + ", " + gen.ordFn(Type.elementOf(t)) + ");");
                return null;
            }
            case DEDUP -> {
                Type t = args.get(0).expr().type;
                Type elem = Type.elementOf(t);
                compactInPlace(args.get(0).expr(), (sp, w, i) -> w + " == 0 || !" + (t instanceof Type.Str
                    ? "(" + sp + "->b[" + w + " - 1] == " + sp + "->b[" + i + "])"
                    : "(" + gen.eqExpr(elem, elem, sp + "->v[" + w + " - 1]", sp + "->v[" + i + "]") + " != 0)"));
                return null;
            }
            case BINARY_SEARCH, LOWER_BOUND, UPPER_BOUND -> {
                Expr xs = args.get(0).expr();
                Type elem = Type.elementOf(xs.type);
                String h = gen.lowerLvalue(xs);
                // A str needle of any capacity: al_cmp_bytes compares its bytes and length as they are.
                String x = elem instanceof Type.Str ? gen.lowerLvalue(args.get(1).expr()) : gen.keyLvalue(args.get(1).expr(), elem);
                String n = CGen.lenOf(xs.type, h);
                String lo = gen.fresh(), hi = gen.fresh(), mid = gen.fresh();
                boolean search = c.builtin == Builtin.BINARY_SEARCH;
                String r = gen.tmp(Type.I64, search ? "-1" : "0");
                gen.open("{");
                gen.emit("uint32_t " + lo + " = 0, " + hi + " = " + n + ", " + mid + ";");
                gen.open("while (" + lo + " < " + hi + ") {");
                gen.emit(mid + " = " + lo + " + (" + hi + " - " + lo + ") / 2u;");
                gen.emit("if (" + gen.cmpExpr(elem, "(" + h + ").v[" + mid + "]", x) + (c.builtin == Builtin.UPPER_BOUND ? " <= 0" : " < 0")
                    + ") " + lo + " = " + mid + " + 1u;");
                gen.emit("else " + hi + " = " + mid + ";");
                gen.close("}");
                if (search) {
                    gen.emit("if (" + lo + " < " + n + " && " + gen.cmpExpr(elem, "(" + h + ").v[" + lo + "]", x) + " == 0) " + r
                        + " = (int64_t)" + lo + ";");
                } else {
                    gen.emit(r + " = (int64_t)" + lo + ";");
                }
                gen.close("}");
                return r;
            }
            case INSERT -> {
                Type t = args.get(0).expr().type;
                if (t instanceof Type.MapT mt) {
                    String place = gen.lower(args.get(0).expr());
                    String key = gen.keyLvalue(args.get(1).expr(), mt.key());
                    String val = gen.keyLvalue(args.get(2).expr(), mt.value());
                    gen.emit("*al_put_" + gen.keyedFns(mt) + "(&(" + place + "), &" + key + ", " + at + ") = " + val + ";");
                    return null;
                }
                if (t instanceof Type.SetT st) {
                    String place = gen.lower(args.get(0).expr());
                    String key = gen.keyLvalue(args.get(1).expr(), st.elem());
                    gen.emit("al_ins_" + gen.keyedFns(st) + "(&(" + place + "), &" + key + ", " + at + ");");
                    return null;
                }
                String place = gen.lower(args.get(0).expr());
                String pos = gen.position(args.get(1).expr());
                Type elem = Type.elementOf(t);
                String vt = element(c, 2, elem);
                String arr = elems(t, place);
                String i = gen.tmp(Type.U32, "al_pos_at_most(" + pos + ", (" + place + ").len, \"insert position\", " + at + ")");
                full(place, Type.capacity(t), "insert into a full " + (t instanceof Type.Str ? "str" : "list"), at);
                String k = gen.fresh();
                gen.scopedLoop(k, "for (" + k + " = (" + place + ").len; " + k + " > " + i + "; " + k + "--) " + arr + "[" + k + "] = " + arr + "[" + k + " - 1];");
                gen.emit(arr + "[" + i + "] = " + vt + ";");
                gen.emit("(" + place + ").len++;");
                return null;
            }
            case REMOVE -> {
                Type t = args.get(0).expr().type;
                if (t instanceof Type.MapT || t instanceof Type.SetT) {
                    Type kt = t instanceof Type.MapT mt ? mt.key() : ((Type.SetT) t).elem();
                    String place = gen.lower(args.get(0).expr());
                    String key = gen.keyLvalue(args.get(1).expr(), kt);
                    return gen.tmp(Type.BOOL, "al_del_" + gen.keyedFns(t) + "(&(" + place + "), &" + key + ")");
                }
                String place = gen.lower(args.get(0).expr());
                Expr ie = args.get(1).expr();
                String idx = gen.lower(ie);
                String check = Type.kind(ie.type).signed ? "al_idx_s((int64_t)(" + idx + "), (" + place + ").len, " + at + ")"
                    : "al_idx_u((uint64_t)(" + idx + "), (" + place + ").len, " + at + ")";
                String i = gen.tmp(Type.U32, check);
                String arr = elems(t, place);
                String r = gen.tmp(Type.elementOf(t), arr + "[" + i + "]");
                String k = gen.fresh();
                gen.scopedLoop(k, "for (" + k + " = " + i + "; " + k + " + 1 < (" + place + ").len; " + k + "++) " + arr + "[" + k + "] = " + arr + "[" + k + " + 1];");
                gen.emit("(" + place + ").len--;");
                return r;
            }
            case COMPARE -> {
                Type t = args.get(0).expr().type;
                String a = gen.lowerLvalue(args.get(0).expr());
                String b = gen.lowerLvalue(args.get(1).expr());
                String cmp = gen.tmp(Type.I32, "(int32_t)(" + gen.cmpExpr(t, a, b) + ")");
                return gen.tmp(Type.I64, "(int64_t)((" + cmp + " > 0) - (" + cmp + " < 0))");
            }
            case KEYS, VALUES -> {
                String m = gen.lowerLvalue(args.get(0).expr());
                String r = gen.tmp(c.type, "{0}");
                String from = c.builtin == Builtin.KEYS ? "k" : "v";
                gen.open("{");
                gen.emit("uint32_t al_i;");
                gen.emit(r + ".len = (" + m + ").len;");
                gen.emit("for (al_i = 0; al_i < (" + m + ").len; al_i++) " + r + ".v[al_i] = (" + m + ")." + from + "[al_i];");
                gen.close("}");
                return r;
            }
            case VARIANTS -> {
                List<String> vals = new ArrayList<>();
                for (Arg a : args) vals.add(gen.lower(a.expr()));
                String r = gen.tmp(c.type, "{0}");
                for (int i = 0; i < vals.size(); i++) gen.emit(r + ".v[" + i + "] = " + vals.get(i) + ";");
                return r;
            }
            case GET_OR -> {
                Type.MapT mt = (Type.MapT) args.get(0).expr().type;
                String m = gen.lowerLvalue(args.get(0).expr());
                String key = gen.keyLvalue(args.get(1).expr(), mt.key());
                String d = gen.keyLvalue(args.get(2).expr(), mt.value());
                String found = gen.fresh(), i = gen.fresh();
                gen.emit("int " + found + ";");
                gen.emit("uint32_t " + i + " = al_find_" + gen.keyedFns(mt) + "(&(" + m + "), &" + key + ", &" + found + ");");
                return gen.tmp(mt.value(), found + " ? (" + m + ").v[" + i + "] : " + d);
            }
            case MIN_BY, MAX_BY -> {
                Expr xs = args.get(0).expr();
                String h = gen.lowerLvalue(xs);
                String n = nonEmpty(c, xs, h, at);
                String best = gen.fresh(), i = gen.fresh();
                String x = "(" + h + ").v[" + i + "]";
                String y = "(" + h + ").v[" + best + "]";
                gen.emit("uint32_t " + best + " = 0;");
                gen.openLoop(i, "for (" + i + " = 1; " + i + " < " + n + "; " + i + "++) {");
                gen.emit("if (" + (c.builtin == Builtin.MIN_BY ? fnArgCall(c, x, y) : fnArgCall(c, y, x)) + ") " + best + " = " + i + ";");
                gen.close(2);
                return gen.tmp(c.type, y);
            }
            case POP_FRONT -> {
                Type t = args.get(0).expr().type;
                String place = gen.lower(args.get(0).expr());
                if (t instanceof Type.DequeT d) {
                    gen.emit("if ((" + place + ").len == 0) AL_TRAP(\"R0012\", \"pop_front from an empty deque\", " + at + ");");
                    String r = gen.tmp(d.elem(), "(" + place + ").v[(" + place + ").head]");
                    gen.emit("(" + place + ").head = ((" + place + ").head + 1u) % " + Math.max(1, d.cap()) + "u;");
                    gen.emit("(" + place + ").len--;");
                    return r;
                }
                String kind = t instanceof Type.Str ? "str" : "list";
                String arr = elems(t, place);
                gen.emit("if ((" + place + ").len == 0) AL_TRAP(\"R0012\", \"pop_front from an empty " + kind + "\", " + at + ");");
                String r = gen.tmp(Type.elementOf(t), arr + "[0]");
                String k = gen.fresh();
                gen.scopedLoop(k, "for (" + k + " = 1; " + k + " < (" + place + ").len; " + k + "++) " + arr + "[" + k + " - 1] = " + arr + "[" + k + "];");
                gen.emit("(" + place + ").len--;");
                return r;
            }
            case SWAP -> {
                if (args.size() == 2) {
                    Type t = args.get(0).expr().type;
                    String a = gen.lower(args.get(0).expr());
                    String b = gen.lower(args.get(1).expr());
                    exchange(t, gen.fresh(), a, b);
                    return null;
                }
                Type t = args.get(0).expr().type;
                String place = gen.lower(args.get(0).expr());
                String sp = gen.fresh();
                gen.emit(gen.ct(t) + " *" + sp + " = &(" + place + ");");
                String len = t instanceof Type.ArrayT arr ? arr.len() + "u" : sp + "->len";
                // Both indices are evaluated before either is checked, as the interpreter does.
                String[] idx = new String[2];
                for (int k = 0; k < 2; k++) {
                    Expr ie = args.get(1 + k).expr();
                    idx[k] = gen.tmp(ie.type, gen.lower(ie));
                }
                String[] ij = new String[2];
                for (int k = 0; k < 2; k++) {
                    Expr ie = args.get(1 + k).expr();
                    ij[k] = gen.tmp(Type.U32, Type.kind(ie.type).signed ? "al_idx_s((int64_t)(" + idx[k] + "), " + len + ", " + at + ")"
                        : "al_idx_u((uint64_t)(" + idx[k] + "), " + len + ", " + at + ")");
                }
                Type elem = Type.elementOf(t);
                String arr = sp + "->" + (t instanceof Type.Str ? "b" : "v");
                exchange(elem, gen.fresh(), arr + "[" + ij[0] + "]", arr + "[" + ij[1] + "]");
                return null;
            }
            case COMPLEMENT -> {
                Type.SetT st = (Type.SetT) c.type;
                String a = gen.lowerLvalue(args.get(0).expr());
                int n = ((Type.EnumT) st.elem()).decl().variants.size();
                String r = gen.tmp(st, "{0}");
                String i = gen.fresh(), tag = gen.fresh();
                gen.open("{");
                gen.emit("uint32_t " + i + " = 0, " + tag + ";");
                gen.open("for (" + tag + " = 0; " + tag + " < " + n + "u; " + tag + "++) {");
                gen.open("if (" + i + " < (" + a + ").len && (" + a + ").v[" + i + "].tag == " + tag + ") {");
                gen.emit(i + "++;");
                gen.emit("continue;");
                gen.close("}");
                gen.emit("if (" + r + ".len >= " + st.cap() + "u) AL_TRAP(\"R0004\", \"complement exceeds set capacity " + st.cap() + "\", " + at + ");");
                gen.emit(r + ".v[" + r + ".len++].tag = " + tag + ";");
                gen.close(2);
                return r;
            }
            case TO_BITS -> {
                String a = gen.lowerLvalue(args.get(0).expr());
                String r = gen.tmp(Type.U64, "0");
                String i = gen.fresh();
                gen.open("{");
                gen.emit("uint32_t " + i + ";");
                gen.emit("for (" + i + " = 0; " + i + " < (" + a + ").len; " + i + "++) " + r + " |= (uint64_t)1 << (" + a + ").v[" + i + "].tag;");
                gen.close("}");
                return r;
            }
            case FROM_BITS -> {
                String bits = gen.lower(args.get(0).expr());
                Type.SetT st = (Type.SetT) ((Type.EnumT) c.type).decl().variants.get(1).payload.get(0);
                int n = ((Type.EnumT) st.elem()).decl().variants.size();
                String b = gen.tmp(Type.U64, bits);
                String r = gen.tmp(st, "{0}");
                String ok = gen.fresh(), tag = gen.fresh();
                gen.emit("int " + ok + " = " + (n < 64 ? "(" + b + " >> " + n + ") == 0" : "1") + ";");
                gen.open("if (" + ok + ") {");
                gen.emit("uint32_t " + tag + ";");
                gen.open("for (" + tag + " = 0; " + tag + " < " + n + "u; " + tag + "++) {");
                gen.open("if (((" + b + " >> " + tag + ") & 1u) != 0) {");
                gen.open("if (" + r + ".len >= " + st.cap() + "u) {");
                gen.emit(ok + " = 0;");
                gen.emit("break;");
                gen.close("}");
                gen.emit(r + ".v[" + r + ".len++].tag = " + tag + ";");
                gen.close(3);
                return optionValue(c.type, ok, r);
            }
            case UNION, INTERSECTION, DIFFERENCE, SYMMETRIC_DIFFERENCE -> {
                Type.SetT st = (Type.SetT) c.type;
                String a = gen.lowerLvalue(args.get(0).expr());
                String b = gen.lowerLvalue(args.get(1).expr());
                String r = gen.tmp(st, "{0}");
                String i = gen.fresh(), j = gen.fresh(), o = gen.fresh();
                boolean union = c.builtin == Builtin.UNION;
                boolean both = union || c.builtin == Builtin.SYMMETRIC_DIFFERENCE;
                String x = "(" + a + ").v[" + i + "]";
                String y = "(" + b + ").v[" + j + "]";
                gen.open("{");
                gen.emit("uint32_t " + i + " = 0, " + j + " = 0;");
                gen.emit("int " + o + ";");
                gen.open("while (" + i + " < (" + a + ").len" + (both ? " || " + j + " < (" + b + ").len" : "") + ") {");
                gen.emit(o + " = " + i + " == (" + a + ").len ? 1 : " + j + " == (" + b + ").len ? -1 : (" + gen.cmpExpr(st.elem(), x, y) + ");");
                if (union) {
                    gen.emit("if (" + r + ".len >= " + st.cap() + "u) AL_TRAP(\"R0004\", \"union exceeds set capacity " + st.cap() + "\", " + at + ");");
                    gen.emit(r + ".v[" + r + ".len++] = " + o + " <= 0 ? " + x + " : " + y + ";");
                } else if (both) {
                    gen.open("if (" + o + " != 0) {");
                    gen.emit("if (" + r + ".len >= " + st.cap() + "u) AL_TRAP(\"R0004\", \"symmetric_difference exceeds set capacity "
                        + st.cap() + "\", " + at + ");");
                    gen.emit(r + ".v[" + r + ".len++] = " + o + " < 0 ? " + x + " : " + y + ";");
                    gen.close("}");
                } else {
                    gen.emit("if (" + o + (c.builtin == Builtin.INTERSECTION ? " == 0" : " < 0") + ") " + r + ".v[" + r + ".len++] = " + x + ";");
                }
                gen.emit("if (" + o + " <= 0) " + i + "++;");
                gen.emit("if (" + o + " >= 0) " + j + "++;");
                gen.close(2);
                return r;
            }
            case IS_SORTED -> {
                Expr xs = args.get(0).expr();
                String h = gen.lowerLvalue(xs);
                boolean str = xs.type instanceof Type.Str;
                String n = str ? "(" + h + ").len" : CGen.lenOf(xs.type, h);
                String r = gen.tmp(Type.BOOL, "true");
                String i = gen.fresh();
                String prev = "(" + h + ")." + (str ? "b" : "v") + "[" + i + " - 1]";
                String cur = "(" + h + ")." + (str ? "b" : "v") + "[" + i + "]";
                gen.openLoop(i, "for (" + i + " = 1; " + i + " < " + n + "; " + i + "++) {");
                gen.emit("if (" + (str ? prev + " > " + cur : gen.cmpExpr(Type.elementOf(xs.type), prev, cur) + " > 0") + ") { " + r
                    + " = false; break; }");
                gen.close(2);
                return r;
            }
            case EXTEND -> {
                Type t = args.get(0).expr().type;
                Type elem = Type.elementOf(t);
                int cap = ((Type.ListT) t).cap();
                String place = gen.lower(args.get(0).expr());
                Expr ys = args.get(1).expr();
                String h = gen.lowerLvalue(ys);
                String n = CGen.lenOf(ys.type, h);
                String sp = gen.fresh(), i = gen.fresh();
                gen.open("{");
                gen.emit(gen.ct(t) + " *" + sp + " = &(" + place + ");");
                gen.emit("uint32_t " + i + ";");
                gen.trapIf(n + " > " + cap + "u - " + sp + "->len", "R0004", at, CGen.puts("extend exceeds list capacity " + cap + " (length "),
                    "al_fmt_u64(&al_e, " + sp + "->len);", CGen.puts(", adding "), "al_fmt_u64(&al_e, " + n + ");", CGen.puts(")"));
                gen.open("for (" + i + " = 0; " + i + " < " + n + "; " + i + "++) {");
                Type from = Type.elementOf(ys.type);
                gen.emit(sp + "->v[" + sp + "->len++] = " + gen.coerce("(" + h + ").v[" + i + "]", from, elem) + ";");
                gen.close(2);
                return null;
            }
            case FILL -> {
                Type t = args.get(0).expr().type;
                Type elem = Type.elementOf(t);
                String place = gen.lower(args.get(0).expr());
                Expr v = args.get(1).expr();
                String val = gen.tmp(elem, gen.coerce(gen.lower(v), v.type, elem));
                String sp = gen.fresh(), i = gen.fresh();
                String arr = sp + "->" + (t instanceof Type.Str ? "b" : "v");
                String n = t instanceof Type.ArrayT a ? a.len() + "u" : sp + "->len";
                gen.open("{");
                gen.emit(gen.ct(t) + " *" + sp + " = &(" + place + ");");
                gen.emit("uint32_t " + i + ";");
                gen.emit("for (" + i + " = 0; " + i + " < " + n + "; " + i + "++) " + arr + "[" + i + "] = " + val + ";");
                gen.close("}");
                return null;
            }
            case ROTATE -> {
                // Three reversals: of the first r elements, of the rest, then of the whole.
                Type t = args.get(0).expr().type;
                Type elem = Type.elementOf(t);
                String place = gen.lower(args.get(0).expr());
                Expr ke = args.get(1).expr();
                String k = gen.tmp(ke.type, gen.lower(ke));
                String sp = gen.fresh(), n = gen.fresh(), r = gen.fresh(), lo = gen.fresh(), hi = gen.fresh(), x = gen.fresh();
                String arr = sp + "->" + (t instanceof Type.Str ? "b" : "v");
                gen.open("{");
                gen.emit(gen.ct(t) + " *" + sp + " = &(" + place + ");");
                gen.emit("uint32_t " + n + " = " + (t instanceof Type.ArrayT a ? a.len() + "u" : sp + "->len") + ", " + r + ", " + lo + ", "
                    + hi + ";");
                gen.emit(gen.ct(elem) + " " + x + ";");
                gen.open("if (" + n + " > 0) {");
                if (Type.kind(ke.type).signed) {
                    gen.emit("int64_t " + k + "_m = (int64_t)" + k + " % (int64_t)" + n + ";");
                    gen.emit(r + " = (uint32_t)(" + k + "_m < 0 ? " + k + "_m + (int64_t)" + n + " : " + k + "_m);");
                } else {
                    gen.emit(r + " = (uint32_t)((uint64_t)" + k + " % (uint64_t)" + n + ");");
                }
                gen.open("if (" + r + " > 0) {");
                for (String[] seg : new String[][] {{"0", r}, {r, n}, {"0", n}}) {
                    gen.emit(lo + " = " + seg[0] + ";");
                    gen.emit(hi + " = " + seg[1] + ";");
                    gen.open("while (" + lo + " + 1u < " + hi + ") {");
                    gen.emit(hi + "--;");
                    gen.emit(x + " = " + arr + "[" + lo + "];");
                    gen.emit(arr + "[" + lo + "] = " + arr + "[" + hi + "];");
                    gen.emit(arr + "[" + hi + "] = " + x + ";");
                    gen.emit(lo + "++;");
                    gen.close("}");
                }
                gen.close(3);
                return null;
            }
            case GET -> {
                Type.MapT mt = (Type.MapT) args.get(0).expr().type;
                String m = gen.lowerLvalue(args.get(0).expr());
                String key = gen.keyLvalue(args.get(1).expr(), mt.key());
                String found = gen.fresh(), i = gen.fresh();
                gen.emit("int " + found + ";");
                gen.emit("uint32_t " + i + " = al_find_" + gen.keyedFns(mt) + "(&(" + m + "), &" + key + ", &" + found + ");");
                return optionValue(c.type, found, "(" + m + ").v[" + i + "]");
            }
            case FIRST_KEY, LAST_KEY, FLOOR_KEY, CEIL_KEY -> {
                Type t = args.get(0).expr().type;
                String m = gen.lowerLvalue(args.get(0).expr());
                String keys = "(" + m + ")." + (t instanceof Type.MapT ? "k" : "v");
                String len = "(" + m + ").len";
                return switch (c.builtin) {
                    case FIRST_KEY -> optionValue(c.type, len + " > 0u", keys + "[0]");
                    case LAST_KEY -> optionValue(c.type, len + " > 0u", keys + "[" + len + " - 1u]");
                    default -> {
                        Type kt = t instanceof Type.MapT mt ? mt.key() : ((Type.SetT) t).elem();
                        String key = gen.keyLvalue(args.get(1).expr(), kt);
                        String found = gen.fresh(), i = gen.fresh();
                        gen.emit("int " + found + ";");
                        gen.emit("uint32_t " + i + " = al_find_" + gen.keyedFns(t) + "(&(" + m + "), &" + key + ", &" + found + ");");
                        // Not found, i is where the key would go: after the keys before it, before those after it.
                        if (c.builtin == Builtin.FLOOR_KEY) {
                            yield optionValue(c.type, found + " || " + i + " > 0u", keys + "[" + found + " ? " + i + " : " + i + " - 1u]");
                        }
                        yield optionValue(c.type, i + " < " + len, keys + "[" + i + "]");
                    }
                };
            }
            case IS_SUBSET -> {
                Type.SetT st = (Type.SetT) args.get(0).expr().type;
                String a = gen.lowerLvalue(args.get(0).expr());
                String b = gen.lowerLvalue(args.get(1).expr());
                String r = gen.tmp(Type.BOOL, "true");
                String i = gen.fresh(), j = gen.fresh(), o = gen.fresh();
                gen.open("{");
                gen.emit("uint32_t " + i + ", " + j + " = 0;");
                gen.emit("int " + o + ";");
                gen.open("for (" + i + " = 0; " + i + " < (" + a + ").len; " + i + "++) {");
                gen.emit(o + " = 1;");
                gen.open("while (" + j + " < (" + b + ").len) {");
                gen.emit(o + " = " + gen.cmpExpr(st.elem(), "(" + b + ").v[" + j + "]", "(" + a + ").v[" + i + "]") + ";");
                gen.emit("if (" + o + " >= 0) break;");
                gen.emit(j + "++;");
                gen.close("}");
                gen.emit("if (" + o + " != 0) { " + r + " = false; break; }");
                gen.emit(j + "++;");
                gen.close(2);
                return r;
            }
            case FOLD -> {
                Expr xs = args.get(0).expr();
                String h = gen.lowerLvalue(xs);
                String n = CGen.lenOf(xs.type, h);
                Expr init = args.get(1).expr();
                String acc = gen.tmp(c.type, gen.coerce(gen.lower(init), init.type, c.type));
                String i = gen.fresh(), next = gen.fresh();
                gen.openLoop(i, "for (" + i + " = 0; " + i + " < " + n + "; " + i + "++) {");
                // Through a temporary: the function reads the accumulator through a pointer while its result is stored.
                gen.emit(gen.ct(c.type) + " " + next + " = " + fnArgCall(c, acc, "(" + h + ").v[" + i + "]") + ";");
                gen.emit(acc + " = " + next + ";");
                gen.close(2);
                return acc;
            }
            case TRANSFORM -> {
                Expr xs = args.get(0).expr();
                String h = gen.lowerLvalue(xs);
                String n = CGen.lenOf(xs.type, h);
                String r = gen.tmp(c.type, "{0}");
                String i = gen.fresh();
                if (xs.type instanceof Type.ListT) gen.emit(r + ".len = (" + h + ").len;");
                gen.openLoop(i, "for (" + i + " = 0; " + i + " < " + n + "; " + i + "++) {");
                gen.emit(r + ".v[" + i + "] = " + fnArgCall(c, "(" + h + ").v[" + i + "]") + ";");
                gen.close(2);
                return r;
            }
            case ZIP -> {
                Expr ea = args.get(0).expr();
                Expr eb = args.get(1).expr();
                String a = gen.lowerLvalue(ea);
                String b = gen.lowerLvalue(eb);
                String na = CGen.lenOf(ea.type, a);
                String nb = CGen.lenOf(eb.type, b);
                String r = gen.tmp(c.type, "{0}");
                String i = gen.fresh();
                gen.emit(r + ".len = " + na + " < " + nb + " ? " + na + " : " + nb + ";");
                gen.openLoop(i, "for (" + i + " = 0; " + i + " < " + r + ".len; " + i + "++) {");
                gen.emit(r + ".v[" + i + "].e0 = (" + a + ").v[" + i + "];");
                gen.emit(r + ".v[" + i + "].e1 = (" + b + ").v[" + i + "];");
                gen.close(2);
                return r;
            }
            case SHUFFLE -> {
                Type t = args.get(0).expr().type;
                String place = gen.lower(args.get(0).expr());
                String base = elems(t, place);
                String n = CGen.lenOf(t, place);
                String rng = "(uint64_t *)&(" + gen.lower(args.get(1).expr()) + ")";
                gen.emit("al_shuffle(" + base + ", " + n + ", sizeof " + base + "[0], " + rng + ");");
                return null;
            }
            case NEXT_PERMUTATION -> {
                Type t = args.get(0).expr().type;
                String place = gen.lower(args.get(0).expr());
                String base = elems(t, place);
                String n = CGen.lenOf(t, place);
                return gen.tmp(Type.BOOL, "al_next_perm(" + base + ", " + n + ", sizeof " + base + "[0], " + gen.ordFn(Type.elementOf(t)) + ")");
            }
            case NEXT_COMBINATION -> {
                Type t = args.get(0).expr().type;
                String place = gen.lower(args.get(0).expr());
                String n = CGen.lenOf(t, place);
                String total = gen.tmp(Type.I64, gen.lower(args.get(1).expr()));
                return gen.tmp(Type.BOOL, "al_next_comb((" + place + ").v, " + n + ", " + total + ", " + at + ")");
            }
            case UNIQUE -> {
                Type t = args.get(0).expr().type;
                String place = gen.lower(args.get(0).expr());
                if (t instanceof Type.Str) {
                    gen.emit("al_unique_bytes((" + place + ").b, &(" + place + ").len);");
                    return null;
                }
                Type elem = Type.elementOf(t);
                String sp = gen.fresh(), w = gen.fresh(), i = gen.fresh(), j = gen.fresh(), dup = gen.fresh();
                gen.open("{");
                gen.emit(gen.ct(t) + " *" + sp + " = &(" + place + ");");
                gen.emit("uint32_t " + w + " = 0, " + i + ", " + j + ";");
                gen.open("for (" + i + " = 0; " + i + " < " + sp + "->len; " + i + "++) {");
                gen.emit("int " + dup + " = 0;");
                gen.emit("for (" + j + " = 0; " + j + " < " + w + " && !" + dup + "; " + j + "++) " + dup + " = ("
                    + gen.eqExpr(elem, elem, sp + "->v[" + j + "]", sp + "->v[" + i + "]") + " != 0);");
                gen.open("if (!" + dup + ") {");
                gen.emit("if (" + w + " != " + i + ") " + sp + "->v[" + w + "] = " + sp + "->v[" + i + "];");
                gen.emit(w + "++;");
                gen.close(2);
                gen.emit(sp + "->len = " + w + ";");
                gen.close("}");
                return null;
            }
            case FREQUENCIES -> {
                CGen.Into target = gen.takeInto();
                Expr xs = args.get(0).expr();
                String h = gen.lowerLvalue(xs);
                Type.MapT mt = (Type.MapT) c.type;
                String r = gen.dest(c.type, target);
                boolean str = xs.type instanceof Type.Str;
                String n = str ? "(" + h + ").len" : CGen.lenOf(xs.type, h);
                Type elem = Type.elementOf(xs.type);
                String i = gen.fresh();
                String m = gen.keyedFns(mt);
                gen.openLoop(i, "for (" + i + " = 0; " + i + " < " + n + "; " + i + "++) {");
                gen.emit(gen.ct(mt.key()) + " al_k = " + gen.coerce("(" + h + ")." + (str ? "b" : "v") + "[" + i + "]", elem, mt.key()) + ";");
                gen.emit("int al_found;");
                gen.emit("uint32_t al_at = al_find_" + m + "(&" + r + ", &al_k, &al_found);");
                gen.emit("if (al_found) " + r + ".v[al_at] += 1;");
                gen.emit("else *al_put_" + m + "(&" + r + ", &al_k, " + at + ") = 1;");
                gen.close(2);
                return r;
            }
            case FIRST, LAST -> {
                Expr xs = args.get(0).expr();
                String h = gen.lowerLvalue(xs);
                boolean str = xs.type instanceof Type.Str;
                String n = str ? "(" + h + ").len" : CGen.lenOf(xs.type, h);
                String i = c.builtin == Builtin.FIRST ? "0" : n + " - 1u";
                if (xs.type instanceof Type.DequeT d) return optionValue(c.type, n + " > 0", CGen.dequeAt(h, d, i));
                return optionValue(c.type, n + " > 0", "(" + h + ")." + (str ? "b" : "v") + "[" + i + "]");
            }
            case READ_LE, READ_BE -> {
                PrimKind k = Type.kind(c.type);
                int size = k.bits / 8;
                String[] d = gen.bytesOf(args.get(0).expr());
                Type it = args.get(1).expr().type;
                String i = gen.tmp(it, gen.lower(args.get(1).expr()));
                String n = gen.tmp(Type.U32, "(uint32_t)" + d[1]);
                String bad = (Type.kind(it).signed ? "(int64_t)(" + i + ") < 0 || " + n + " < " + size + "u || (int64_t)(" + i
                    + ") > (int64_t)(" + n + " - " + size + "u)" : n + " < " + size + "u || (uint64_t)(" + i + ") > (uint64_t)(" + n + " - "
                    + size + "u)");
                gen.trapIf(bad, "R0003", at, CGen.puts(c.name + "() reads " + size + " bytes from position "), gen.fmtStmt(it, "&al_e", i, "0"),
                    CGen.puts(", but the data has "), "al_fmt_u64(&al_e, (uint64_t)" + n + ");");
                return gen.tmp(c.type, "(" + CGen.cPrim(k) + ")al_read_bytes(" + d[0] + " + (uint32_t)(" + i + "), " + size + ", "
                    + (c.builtin == Builtin.READ_LE ? 1 : 0) + ")");
            }
            case PUSH_LE, PUSH_BE -> {
                Type t = args.get(0).expr().type;
                String place = gen.lower(args.get(0).expr());
                Expr x = args.get(1).expr();
                String v = gen.tmp(x.type, gen.lower(x));
                int size = Type.kind(x.type).bits / 8;
                int cap = Type.capacity(t);
                String data = elems(t, place);
                gen.trapIf(cap + "u - (" + place + ").len < " + size + "u", "R0004", at, CGen.puts(c.name + "() adds " + size + " bytes to "),
                    "al_fmt_u64(&al_e, (uint64_t)(" + place + ").len);", CGen.puts(" of capacity " + cap));
                gen.emit("al_write_bytes(" + data + " + (" + place + ").len, (uint64_t)(" + v + "), " + size + ", "
                    + (c.builtin == Builtin.PUSH_LE ? 1 : 0) + ");");
                gen.emit("(" + place + ").len += " + size + "u;");
                return null;
            }
            default -> throw new IllegalStateException(c.builtin.name);
        }
    }

    /** The C of a call of a secret builtin. */
    private String secretBuiltin(Call c) {
        List<Arg> args = c.args;
        String at = gen.loc(c.span);
        switch (c.builtin) {
            case SEAL -> {
                Expr x = args.get(0).expr();
                Type inner = ((Type.StructT) c.type).decl().fields.get(0).type;
                return built(c.type, null, r -> r + ".f_value = " + gen.coerce(gen.lower(x), x.type, inner) + ";");
            }
            case DECLASSIFY -> {
                return gen.tmp(c.type, "(" + gen.lowerLvalue(args.get(0).expr()) + ").f_value");
            }
            case TRUST -> {
                Expr x = args.get(0).expr();
                return gen.tmp(c.type, gen.coerce(gen.lower(x), x.type, c.type));
            }
            case SECRET_EQ -> {
                String[] a = secretBytes(args.get(0).expr());
                String[] b = secretBytes(args.get(1).expr());
                return gen.tmp(Type.BOOL, "al_secret_eq(" + a[0] + ", " + a[1] + ", " + b[0] + ", " + b[1] + ") != 0");
            }
            case HMAC_SHA256 -> {
                String[] k = secretBytes(args.get(0).expr());
                String[] d = gen.bytesOf(args.get(1).expr());
                String r = gen.tmp(c.type, "{0}");
                gen.emit("al_hmac_sha256_hex(" + r + ".b, " + k[0] + ", " + k[1] + ", " + d[0] + ", " + d[1] + ");");
                gen.emit(r + ".len = 64u;");
                return r;
            }
            case HMAC_SHA1, HMAC_SHA512 -> {
                String[] k = secretBytes(args.get(0).expr());
                String[] d = gen.bytesOf(args.get(1).expr());
                int n = c.builtin == Builtin.HMAC_SHA1 ? 40 : 128;
                String r = gen.tmp(c.type, "{0}");
                gen.emit("al_hmac_hex(" + r + ".b, " + k[0] + ", " + k[1] + ", " + d[0] + ", " + d[1] + ", " + (n == 40 ? 0 : 1) + ");");
                gen.emit(r + ".len = " + n + "u;");
                return r;
            }
            case TOTP -> {
                String[] k = secretBytes(args.get(0).expr());
                String t = gen.tmp(Type.I64, gen.lower(args.get(1).expr()));
                gen.rangeTrap(t + " < 0", "totp() needs a time of 0 or more, found ", Type.I64, t, at);
                String r = gen.tmp(c.type, "{0}");
                trapIf("!al_totp(" + r + ".b, " + k[0] + ", " + k[1] + ", " + t + ")",
                    "totp() needs the key as Base32 text of at least one byte", at);
                gen.emit(r + ".len = 6u;");
                return r;
            }
            default -> throw new IllegalStateException(c.builtin.name);
        }
    }

    /** min and max, of two numbers or of the elements of xs, and min_index and max_index. */
    private String minOrMax(Call c) {
        List<Arg> args = c.args;
        String at = gen.loc(c.span);
        // An element replaces the best only when it is smaller (larger), so a NaN stays only when it is first, and
        // the first of equal ones is kept.
        String op = c.builtin == Builtin.MIN || c.builtin == Builtin.MIN_INDEX ? "<" : ">";
        if (args.size() == 2) {
            String a = gen.tmp(c.type, gen.lower(args.get(0).expr()));
            String b = gen.tmp(c.type, gen.lower(args.get(1).expr()));
            return "(" + b + " " + op + " " + a + " ? " + b + " : " + a + ")";
        }
        Expr xs = args.get(0).expr();
        String h = gen.lowerLvalue(xs);
        String n = nonEmpty(c, xs, h, at);
        boolean index = c.builtin == Builtin.MIN_INDEX || c.builtin == Builtin.MAX_INDEX;
        String best = index ? gen.fresh() : gen.tmp(c.type, "(" + h + ").v[0]");
        String i = gen.fresh();
        if (index) gen.emit("uint32_t " + best + " = 0;");
        gen.openLoop(i, "for (" + i + " = 1; " + i + " < " + n + "; " + i + "++) {");
        String x = "(" + h + ").v[" + i + "]";
        gen.emit(index ? "if (" + x + " " + op + " (" + h + ").v[" + best + "]) " + best + " = " + i + ";"
            : "if (" + x + " " + op + " " + best + ") " + best + " = " + x + ";");
        gen.close(2);
        return index ? gen.tmp(Type.I64, "(int64_t)" + best) : best;
    }

    /** sum and product of the elements of xs, and prefix_sums, the sum up to each. */
    private String sumOrProduct(Call c) {
        List<Arg> args = c.args;
        Expr xs = args.get(0).expr();
        String h = gen.lowerLvalue(xs);
        String n = CGen.lenOf(xs.type, h);
        Type elem = Type.elementOf(xs.type);
        PrimKind k = Type.kind(elem);
        String r = c.builtin == Builtin.PREFIX_SUMS ? gen.tmp(c.type, "{0}") : null;
        if (r != null && c.type instanceof Type.ListT) gen.emit(r + ".len = " + n + ";");
        boolean product = c.builtin == Builtin.PRODUCT;
        String total = gen.tmp(elem, (product ? "1" : "0") + (k.isFloat ? ".0" : ""));
        String i = gen.fresh();
        gen.openLoop(i, "for (" + i + " = 0; " + i + " < " + n + "; " + i + "++) {");
        gen.emit(total + " = " + gen.arith(product ? BinOp.MUL : BinOp.ADD, k, k, total, "(" + h + ").v[" + i + "]", c.span) + ";");
        if (r != null) gen.emit(r + ".v[" + i + "] = " + total + ";");
        gen.close(2);
        return r != null ? r : total;
    }

    /** The builtins that write their text into a str it must fit: fixed, pad_left, to_json, format_duration and the like. */
    private String formattedText(Call c) {
        String at = gen.loc(c.span);
        // Stored in a str: the text is written into it, and must fit.
        CGen.Into target = gen.takeInto();
        Consumer<String> w = gen.format(c);
        int cap = ((Type.Str) c.type).cap();
        String r = gen.dest(c.type, target);
        gen.open("{");
        gen.emit("al_out al_o = {0, " + r + ".b, " + cap + "u, 0u};");
        w.accept("&al_o");
        gen.emit("if (al_o.len > " + cap + "u) al_need_trap(\"" + (c.fstring ? "the f-string" : c.name) + "\", al_o.len, " + cap + "u, " + at + ");");
        gen.emit(r + ".len = al_o.len;");
        gen.close("}");
        return r;
    }

    /** url_port and parse_time: an i64 read from text, as an Option. */
    private String i64FromText(Call c) {
        List<Arg> args = c.args;
        String v = gen.lowerLvalue(args.get(0).expr());
        String out = gen.fresh();
        gen.emit("int64_t " + out + " = 0;");
        String fn = c.builtin == Builtin.URL_PORT ? "al_url_port" : "al_parse_time";
        String ok = gen.tmp(Type.BOOL, fn + "((" + v + ").b, (" + v + ").len, &" + out + ") != 0");
        return optionValue(c.type, ok, out);
    }

    /** Traps (R0013) with the message, a constant, when the C condition cond holds. */
    void trapIf(String cond, String message, String at) {
        gen.emit("if (" + cond + ") AL_TRAP(\"R0013\", " + CGen.cString(CGen.utf8(message)) + ", " + at + ");");
    }

    /**
     * The condition under which an integer v of kind from fits the integer kind to, as a C expression, written so that
     * no comparison in it is always true or false, which C compilers reject.
     */
    static String intFits(PrimKind from, PrimKind to, String v) {
        String max = (to.signed ? "INT" : "UINT") + to.bits + "_MAX";
        if (from.signed && to.signed) {
            return to.bits < from.bits ? "(int64_t)(" + v + ") >= INT" + to.bits + "_MIN && (int64_t)(" + v + ") <= " + max : "1";
        }
        if (from.signed) {
            String pos = "(int64_t)(" + v + ") >= 0";
            return to.bits < from.bits ? pos + " && (uint64_t)(int64_t)(" + v + ") <= " + max : pos;
        }
        if (to.signed) return to.bits <= from.bits ? "(uint64_t)(" + v + ") <= (uint64_t)" + max : "1";
        return to.bits < from.bits ? "(uint64_t)(" + v + ") <= " + max : "1";
    }

    /** try_convert(x): an Option of the conversion, Option.None where it would trap. */
    String tryConvert(Call c) {
        Expr x = c.args.get(0).expr();
        Type to = ((Type.EnumT) c.type).decl().variants.get(1).payload.get(0);
        if (to instanceof Type.Str || to instanceof Type.ListT) {
            String v = gen.lowerLvalue(x);
            int cap = Type.capacity(to);
            String ok = gen.tmp(Type.BOOL, "(" + v + ").len <= " + cap + "u");
            String r = gen.tmp(to, "{0}");
            gen.open("if (" + ok + ") {");
            if (to instanceof Type.Str) {
                gen.emit(r + ".len = al_copy_bytes(" + r + ".b, (" + v + ").b, (" + v + ").len);");
            } else {
                gen.emit("uint32_t al_i;");
                gen.emit("for (al_i = 0; al_i < (" + v + ").len; al_i++) " + r + ".v[al_i] = (" + v + ").v[al_i];");
                gen.emit(r + ".len = (" + v + ").len;");
            }
            gen.close("}");
            return optionValue(c.type, ok, r);
        }
        PrimKind k = Type.kind(to);
        String out = gen.tmp(to, "0");
        String ok;
        if (x.type instanceof Type.Str) {
            String v = gen.lowerLvalue(x);
            String carrier = gen.fresh();
            String max = "(uint64_t)" + (k.signed ? "INT" : "UINT") + k.bits + "_MAX";
            gen.emit((k.signed ? "int64_t " : "uint64_t ") + carrier + " = 0;");
            ok = gen.tmp(Type.BOOL, (k.signed ? "al_try_str_s((" : "al_try_str_u((") + v + ").b, (" + v + ").len, " + max + ", &" + carrier
                + ") != 0");
            gen.emit(out + " = (" + CGen.cPrim(k) + ")" + carrier + ";");
        } else if (Type.isFloat(x.type)) {
            String v = gen.tmp(Type.F64, "(double)(" + gen.lower(x) + ")");
            String d = gen.fresh();
            gen.emit("double " + d + " = 0.0;");
            ok = gen.tmp(Type.BOOL, "al_f2i_try(" + v + ", " + k.min() + ".0, " + k.max().add(java.math.BigInteger.ONE) + ".0, &" + d + ") != 0");
            gen.emit(out + " = (" + CGen.cPrim(k) + ")" + d + ";");
        } else {
            String v = gen.tmp(x.type, gen.lower(x));
            ok = gen.tmp(Type.BOOL, intFits(Type.kind(x.type), k, v));
            gen.emit(out + " = (" + CGen.cPrim(k) + ")" + v + ";");
        }
        return optionValue(c.type, ok, out);
    }

    /** format_date(days) or format_datetime(seconds): a str of a fixed length, YYYY-MM-DD or YYYY-MM-DDTHH:MM:SSZ. */
    private String formatDate(Call c, String at) {
        String z = gen.tmp(Type.I64, gen.lower(c.args.get(0).expr()));
        String r = gen.tmp(c.type, "{0}");
        gen.emit("al_" + c.builtin.name + "(" + r + ".b, " + z + ", " + at + ");");
        gen.emit(r + ".len = " + ((Type.Str) c.type).cap() + "u;");
        return r;
    }

    /** Traps (R0013) if the pattern in the al_re re, which has backreferences, backtracked past its limits as it ran. */
    void backtracked(Call c, String re, String at) {
        gen.trapIf(re + ".overflow", "R0013", at, CGen.puts(c.name + "() pattern " + alang.interp.Regex.BACKTRACKED));
    }

    /**
     * The state of the regular expression being run: one for the whole program, as no regex builtin runs while another
     * uses it (their arguments are worked out first, and they call no function of the program). It is some 80 KB, too
     * much for the stack of each call: a function with many calls would not fit a 1 MB stack where the C compiler gives
     * each block's variables a place of their own.
     */
    static final String REGEX_STATE = "al_re_state";

    /**
     * Compiles the pattern in the lvalue p into the al_re re, the program's {@link #REGEX_STATE}, with captures for
     * re_captures; traps if it is not valid.
     */
    void compileRegex(Call c, String re, String p, String at) {
        if (gen.doneHelpers.add(REGEX_STATE)) gen.helpers.append("static al_re " + REGEX_STATE + ";\n\n");
        gen.trapIf("al_re_compile(&" + re + ", (" + p + ").b, (" + p + ").len, " + (c.builtin == Builtin.RE_CAPTURES ? 1 : 0) + ") < 0",
            "R0013", at, CGen.puts(c.name + "() pattern is not valid: "), "al_puts_c(&al_e, " + re + ".why);",
            "if (" + re + ".esc != 0) { char al_c = (char)" + re + ".esc; al_put(&al_e, &al_c, 1); }", CGen.puts(" at byte "),
            "al_fmt_u64(&al_e, " + re + ".at);");
    }

    /**
     * Adds the bytes [from, to) of the str in the lvalue s to the list of strs r, as split and the functions like it do:
     * traps (R0004) if the list is full or the piece does not fit a str of the list.
     */
    void pushPiece(Call c, Type.ListT lt, String r, String s, String from, String to, String at) {
        int k = ((Type.Str) lt.elem()).cap();
        gen.emit("if (" + r + ".len >= " + lt.cap() + "u) al_pieces_trap(" + CGen.cString(CGen.utf8(c.name + " makes more than " + lt.cap()
            + " pieces, the capacity of " + lt)) + ", " + at + ");");
        gen.emit("if (" + to + " - " + from + " > " + k + "u) al_named_piece_trap(\"" + c.name + "\", " + to + " - " + from + ", " + k
            + "u, " + at + ");");
        gen.emit(r + ".v[" + r + ".len].len = al_copy_bytes(" + r + ".v[" + r + ".len].b, (" + s + ").b + " + from + ", " + to + " - "
            + from + ");");
        gen.emit(r + ".len++;");
    }

    /**
     * split_csv (try_ false) or try_split_csv: the fields of the str in the lvalue v into the list r, as Stdlib.csv reads
     * them and in the order it checks them. Returns a temporary that is 1, or 0 when try_split_csv gave up.
     */
    String csvFields(Type.ListT lt, String r, String v, String sep, boolean try_, String at) {
        int k = ((Type.Str) lt.elem()).cap();
        String ok = try_ ? gen.tmp(Type.BOOL, "1") : null;
        String n = gen.fresh(), pos = gen.fresh(), flen = gen.fresh(), bad = gen.fresh(), st = gen.fresh();
        String full = CGen.cString(CGen.utf8("split_csv makes more than " + lt.cap() + " pieces, the capacity of " + lt));
        gen.open("{");
        gen.emit("uint32_t " + n + " = (" + v + ").len, " + pos + " = 0, " + flen + " = 0, " + bad + " = 0;");
        gen.emit("int " + st + ";");
        gen.emit("if (" + n + " > 0 && (" + v + ").b[" + n + " - 1] == 13) " + n + "--;");
        gen.emit(r + ".len = 0;");
        gen.open("while (" + pos + " <= " + n + ") {");
        String fail = try_ ? "{ " + r + ".len = 0; " + ok + " = 0; break; }" : null;
        gen.emit("if (" + r + ".len >= " + lt.cap() + "u) " + (try_ ? fail : "al_pieces_trap(" + full + ", " + at + ");"));
        gen.emit(st + " = al_csv_field((" + v + ").b, " + n + ", &" + pos + ", " + sep + ", " + r + ".v[" + r + ".len].b, " + k + "u, &"
            + flen + ", &" + bad + ");");
        gen.emit("if (" + st + " != 0) " + (try_ ? fail : "al_csv_trap(" + st + ", " + bad + ", " + at + ");"));
        gen.emit("if (" + flen + " > " + k + "u) " + (try_ ? fail : "al_named_piece_trap(\"split_csv\", " + flen + ", " + k + "u, " + at + ");"));
        gen.emit(r + ".v[" + r + ".len].len = " + flen + ";");
        gen.emit(r + ".len++;");
        gen.close("}");
        gen.close("}");
        return ok;
    }

    /** The bytes of a str, or of a Secret<str[N]>, and their number: a text of secret_eq or the key of hmac_sha256. */
    String[] secretBytes(Expr e) {
        String v = gen.lowerLvalue(e);
        String s = Type.isSecret(e.type) ? "(" + v + ").f_value" : "(" + v + ")";
        return new String[] {s + ".b", s + ".len"};
    }

    /** retain() and dedup(): keeps, in order, the elements of the list or str xs that keep tests true. */
    void compactInPlace(Expr xs, CGen.Keep keep) {
        Type t = xs.type;
        String place = gen.lower(xs);
        String sp = gen.fresh(), w = gen.fresh(), i = gen.fresh();
        String v = t instanceof Type.Str ? "b" : "v";
        gen.open("{");
        gen.emit(gen.ct(t) + " *" + sp + " = &(" + place + ");");
        gen.emit("uint32_t " + w + " = 0, " + i + ";");
        gen.open("for (" + i + " = 0; " + i + " < " + sp + "->len; " + i + "++) {");
        gen.open("if (" + keep.test(sp, w, i) + ") {");
        gen.emit("if (" + w + " != " + i + ") " + sp + "->" + v + "[" + w + "] = " + sp + "->" + v + "[" + i + "];");
        gen.emit(w + "++;");
        gen.close(2);
        gen.emit(sp + "->len = " + w + ";");
        gen.close("}");
    }

    /** split() and words() into a list of type t: the pieces in turn, each checked for room and then for size. */
    String splitFn(Type.ListT t) {
        String name = "al_split_" + CGen.mangle(t);
        if (!gen.doneHelpers.add(name)) return name;
        int k = ((Type.Str) t.elem()).cap();
        String full = CGen.cString(CGen.utf8(" makes more than " + t.cap() + " pieces, the capacity of " + t));
        // With try_, a list it does not fit is left empty and 0 returned (try_split, try_words), not a trap.
        gen.helpers.append("static int ").append(name).append("(").append(gen.ct(t)).append(" *r, const uint8_t *s, uint32_t n, ")
            .append("const uint8_t *sep, uint32_t sn, int words, int try_, int line, int col) {\n")
            .append("    uint32_t pos = 0, end;\n")
            .append("    int last = 0;\n")
            .append("    r->len = 0;\n")
            .append("    if (!words && sn == 0) AL_TRAP(\"R0013\", \"split separator is empty\", line, col);\n")
            .append("    for (;;) {\n")
            .append("        if (words) {\n")
            .append("            while (pos < n && al_is_space(s[pos])) pos++;\n")
            .append("            if (pos == n) break;\n")
            .append("            end = pos;\n")
            .append("            while (end < n && !al_is_space(s[end])) end++;\n")
            .append("        } else {\n")
            .append("            int64_t hit = al_find_bytes(s, n, sep, sn, pos);\n")
            .append("            last = hit < 0;\n")
            .append("            end = last ? n : (uint32_t)hit;\n")
            .append("        }\n")
            .append("        if (try_ && (r->len >= ").append(t.cap()).append("u || end - pos > ").append(k).append("u)) {\n")
            .append("            r->len = 0;\n")
            .append("            return 0;\n")
            .append("        }\n")
            .append("        if (r->len >= ").append(t.cap()).append("u) {\n")
            .append("            al_out e = al_trap_begin(\"R0004\");\n")
            .append("            if (words) AL_PUTS(&e, \"words\");\n")
            .append("            else AL_PUTS(&e, \"split\");\n")
            .append("            AL_PUTS(&e, ").append(full).append(");\n")
            .append("            al_trap_end(&e, line, col);\n")
            .append("        }\n")
            .append("        if (end - pos > ").append(k).append("u) al_piece_trap(words, end - pos, ").append(k).append("u, line, col);\n")
            .append("        r->v[r->len].len = al_copy_bytes(r->v[r->len].b, s + pos, end - pos);\n")
            .append("        r->len++;\n")
            .append("        if (words) {\n")
            .append("            pos = end;\n")
            .append("        } else {\n")
            .append("            if (last) break;\n")
            .append("            pos = end + sn;\n")
            .append("        }\n")
            .append("    }\n")
            .append("    return 1;\n")
            .append("}\n\n");
        return name;
    }

    /** chars() into a list of type t: the code points in turn, each checked for room. */
    String charsFn(Type.ListT t) {
        String name = "al_chars_" + CGen.mangle(t);
        if (!gen.doneHelpers.add(name)) return name;
        String full = CGen.cString(CGen.utf8("chars makes more than " + t.cap() + " code points, the capacity of " + t));
        gen.helpers.append("static void ").append(name).append("(").append(gen.ct(t)).append(" *r, const uint8_t *s, uint32_t n, int line, int col) {\n")
            .append("    uint32_t pos = 0, len;\n")
            .append("    int ok;\n")
            .append("    r->len = 0;\n")
            .append("    while (pos < n) {\n")
            .append("        uint32_t c = al_utf8_next(s, n, pos, &len, &ok);\n")
            .append("        if (r->len >= ").append(t.cap()).append("u) AL_TRAP(\"R0004\", ").append(full).append(", line, col);\n")
            .append("        r->v[r->len++] = c;\n")
            .append("        pos += len;\n")
            .append("    }\n")
            .append("}\n\n");
        return name;
    }

    /** join() of an array or list of str, of type parts, into a str of type t. */
    String joinFn(Type.Str t, Type parts) {
        String name = "al_join_" + CGen.mangle(t) + "_" + CGen.mangle(parts);
        if (!gen.doneHelpers.add(name)) return name;
        String n = parts instanceof Type.ArrayT arr ? arr.len() + "u" : "p->len";
        gen.helpers.append("static void ").append(name).append("(").append(gen.ct(t)).append(" *r, const ").append(gen.ct(parts))
            .append(" *p, const uint8_t *sep, uint32_t sn, int line, int col) {\n")
            .append("    uint32_t i;\n")
            .append("    uint64_t need = 0;\n")
            .append("    for (i = 0; i < ").append(n).append("; i++) need += p->v[i].len + (i > 0 ? sn : 0);\n")
            .append("    if (need > ").append(t.cap()).append("u) al_need_trap(\"join\", need, ").append(t.cap()).append("u, line, col);\n")
            .append("    r->len = 0;\n")
            .append("    for (i = 0; i < ").append(n).append("; i++) {\n")
            .append("        if (i > 0) r->len += al_copy_bytes(r->b + r->len, sep, sn);\n")
            .append("        r->len += al_copy_bytes(r->b + r->len, p->v[i].b, p->v[i].len);\n")
            .append("    }\n")
            .append("}\n\n");
        return name;
    }
}
