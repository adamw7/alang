package alang.check;

import alang.ast.*;
import alang.ast.Ast.*;
import alang.diag.*;
import alang.types.*;
import java.util.*;

/**
 * The checks of calls of builtins ({@link Builtin}): the arguments each one takes, the type of its result,
 * and the diagnostics and fixes for a misuse. Part of the {@link Checker}, which calls {@link #builtin} for
 * every call of a builtin, and which this calls back for expressions, places, names and diagnostics.
 *
 * <p>A builtin is implemented once in each backend, in a class of this name: this checks it,
 * {@code alang.interp.BuiltinCalls} runs it, and {@code alang.cgen.BuiltinCalls} compiles it to C. BuiltinsTest
 * fails when one of the three lacks a builtin.
 */
final class BuiltinCalls {
    private final Checker ck;

    BuiltinCalls(Checker ck) {
        this.ck = ck;
    }

    /** Checks a call of the builtin b and gives the type of its result; {@code expected} is the type the context wants, or null. */
    Type builtin(Call c, Builtin b, Type expected) {
        List<Arg> args = c.args;
        switch (b) {
            case PRINT -> {
                for (Arg a : args) printable(a);
                return Type.VOID;
            }
            case LEN, CAP -> {
                if (!arity(c, 1)) return Type.I64;
                Arg a = args.get(0);
                Type t = readArg(a);
                boolean keyed = t instanceof Type.MapT || t instanceof Type.SetT;
                boolean ok = keyed || (b == Builtin.LEN ? Type.elementOf(t) != null
                    : (t instanceof Type.ListT || t instanceof Type.Str || t instanceof Type.DequeT));
                if (!ok && !Type.isError(t)) {
                    ck.diags.error(Code.E0203, a.span(), b.name + "() needs " + (b == Builtin.LEN ? "an array, list, str, map, set or deque"
                        : "a list, str, map, set or deque") + ", found " + t);
                }
                return Type.I64;
            }
            case PUSH -> {
                if (!arity(c, 2)) return Type.VOID;
                elementArg(args.get(1), collectionArg(c, args.get(0)));
                return Type.VOID;
            }
            case PUSH_FRONT -> {
                if (!arity(c, 2)) return Type.VOID;
                Type t = collectionArg(c, args.get(0));
                if (!(t instanceof Type.DequeT) && !Type.isError(t)) {
                    ck.diags.error(Code.E0203, args.get(0).span(), "push_front() needs a deque, found " + t,
                        t instanceof Type.ListT ? "a list adds at the front with insert(mut xs, 0, value), which moves the "
                            + "others up; a deque[T; N] adds at either end without moving any" : null);
                    elementArg(args.get(1), Type.ERROR);
                    return Type.VOID;
                }
                elementArg(args.get(1), t);
                return Type.VOID;
            }
            case POP, POP_FRONT -> {
                if (!arity(c, 1)) return Type.ERROR;
                Type t = collectionArg(c, args.get(0));
                return Type.isError(t) ? Type.ERROR : Type.elementOf(t);
            }
            case CLEAR -> {
                if (!arity(c, 1)) return Type.VOID;
                if (keyedArg(c, args.get(0)) == null) collectionArg(c, args.get(0));
                return Type.VOID;
            }
            case APPEND -> {
                if (args.isEmpty()) {
                    ck.diags.error(Code.E0204, c.span, "append() needs a target string and at least one value",
                        "append(mut s, \"text\", 42)");
                    return Type.VOID;
                }
                strTarget(b, args.get(0), ", ...)");
                if (args.size() < 2) ck.diags.error(Code.E0204, c.span, "append() needs at least one value to append");
                for (int i = 1; i < args.size(); i++) printable(args.get(i));
                return Type.VOID;
            }
            case ABS -> {
                if (!arity(c, 1)) return Type.ERROR;
                Type t = ck.value(args.get(0), null);
                if (Type.isError(t)) return t;
                if (!Type.isNumeric(t) || !Type.kind(t).signed) {
                    return ck.error(Code.E0203, args.get(0).span(), "abs() needs a signed integer or float, found " + t);
                }
                return t;
            }
            case MIN, MAX, ABS_DIFF -> {
                if (args.size() == 1 && b != Builtin.ABS_DIFF) {
                    Type t = ck.value(args.get(0), null);
                    if (t instanceof Type.ArrayT || t instanceof Type.ListT) return numbersOf(b, args.get(0), t);
                    if (!Type.isError(t)) {
                        ck.diags.error(Code.E0204, c.span, b.name + "() takes 2 argument(s) but 1 were given",
                            "signature: " + b.signature + "; " + b.name + "(xs) takes one array or list of numbers");
                    }
                    return Type.ERROR;
                }
                if (!arity(c, 2)) return Type.ERROR;
                return ck.sameTwo(c, b, Type.isNumeric(expected) ? expected : null, Type::isNumeric, "numbers", null);
            }
            case SUM, PRODUCT -> {
                if (!arity(c, 1)) return Type.ERROR;
                return numbersArg(b, args.get(0));
            }
            case SQRT, FLOOR, CEIL, ROUND, TRUNC, EXP, LOG, LOG2, LOG10, SIN, COS, TAN, ASIN, ACOS, ATAN, CBRT, TANH -> {
                if (!arity(c, 1)) return Type.ERROR;
                Type t = ck.value(args.get(0), Type.F64);
                if (Type.isError(t)) return t;
                if (!Type.isFloat(t)) {
                    return ck.error(Code.E0201, args.get(0).span(), b.name + "() needs f32 or f64, found " + t,
                        "convert first: " + b.name + "(f64(x))");
                }
                return t;
            }
            case ATAN2, HYPOT -> {
                if (!arity(c, 2)) return Type.ERROR;
                return ck.sameTwo(c, b, Type.isFloat(expected) ? expected : Type.F64, Type::isFloat, "floats",
                    b == Builtin.ATAN2 ? "convert them: atan2(f64(y), f64(x))" : "convert them: hypot(f64(x), f64(y))");
            }
            case IS_NAN, IS_FINITE -> {
                if (!arity(c, 1)) return Type.BOOL;
                Type t = ck.value(args.get(0), Type.F64);
                if (!Type.isFloat(t) && !Type.isError(t)) {
                    ck.diags.error(Code.E0201, args.get(0).span(), b.name + "() needs f32 or f64, found " + t,
                        Type.isInt(t) ? "an integer is always finite and never NaN" : null);
                }
                return Type.BOOL;
            }
            case CHECKED_ADD, CHECKED_SUB, CHECKED_MUL -> {
                if (!arity(c, 2)) return Type.ERROR;
                Type hint = expected instanceof Type.EnumT et && Ast.origin(et.decl()) == ck.enums.get("Option")
                    && Type.isInt(et.decl().variants.get(1).payload.get(0)) ? et.decl().variants.get(1).payload.get(0) : null;
                Type t = ck.sameTwo(c, b, hint, Type::isInt, "integers", null);
                return Type.isError(t) ? t : optionOf(t);
            }
            case MUL_MOD -> {
                if (!arity(c, 3)) return Type.ERROR;
                for (Arg a : args) ck.noMut(a);
                Type[] ts = ck.sameTypeOperands(args.get(0).expr(), args.get(1).expr(), Type.isInt(expected) ? expected : null);
                if (Type.isError(ts[0]) || Type.isError(ts[1])) {
                    ck.expr(args.get(2).expr(), null);
                    return Type.ERROR;
                }
                Type mt = ck.expr(args.get(2).expr(), ts[0]);
                if (Type.isError(mt)) return Type.ERROR;
                if (!Type.isInt(ts[0]) || !ts[0].equals(ts[1]) || !ts[0].equals(mt)) {
                    return ck.error(Code.E0201, c.span, "mul_mod() needs three integers of the same type, found "
                        + ts[0] + ", " + ts[1] + " and " + mt);
                }
                return ts[0];
            }
            case CLAMP -> {
                if (!arity(c, 3)) return Type.ERROR;
                for (Arg a : args) ck.noMut(a);
                Type x = sameType(c, args, Type.isNumeric(expected) ? expected : null);
                if (Type.isError(x)) return x;
                if (!Type.isNumeric(x)) {
                    return ck.error(Code.E0201, c.span, "clamp() needs three numbers of the same type, found " + joinArgTypes(args));
                }
                return x;
            }
            case POW -> {
                if (!arity(c, 2)) return Type.ERROR;
                ck.noMut(args.get(0), args.get(1));
                Expr base = args.get(0).expr();
                Expr power = args.get(1).expr();
                // pow(2, 0.5) is a float pow, as 2 + 0.5 is a float sum.
                Type hint = Type.isNumeric(expected) ? expected : Checker.isUntyped(base) && Checker.hasFloatLiteral(power) ? Type.F64 : null;
                Type x = ck.expr(base, hint);
                if (Type.isFloat(x)) {
                    Type n = ck.expr(power, x);
                    if (Type.isError(n)) return Type.ERROR;
                    if (!n.equals(x)) {
                        return ck.error(Code.E0201, args.get(1).span(), "pow() of an " + x + " needs an exponent of the same type, found " + n,
                            "convert it: pow(" + ck.exprText(base) + ", " + x + "(" + ck.exprText(power) + "))");
                    }
                    return x;
                }
                Type n = ck.expr(power, Type.I64);
                if (Type.isError(x) || Type.isError(n)) return Type.ERROR;
                if (!Type.isInt(x)) return ck.error(Code.E0203, args.get(0).span(), "pow() needs an integer or float base, found " + x);
                if (!Type.isInt(n)) {
                    return ck.error(Code.E0203, args.get(1).span(), "pow() of an integer needs an integer exponent, found " + n,
                        Type.isFloat(n) ? "for a float result, make the base a float: pow(f64(" + ck.exprText(base) + "), "
                            + ck.exprText(power) + ")" : null);
                }
                return x;
            }
            case GCD, LCM, WRAPPING_ADD, WRAPPING_SUB, WRAPPING_MUL, SATURATING_ADD, SATURATING_SUB, SATURATING_MUL,
                 REM_EUCLID, DIV_EUCLID -> {
                if (!arity(c, 2)) return Type.ERROR;
                return ck.sameTwo(c, b, Type.isInt(expected) ? expected : null, Type::isInt, "integers", null);
            }
            case ISQRT -> {
                if (!arity(c, 1)) return Type.ERROR;
                Type t = ck.value(args.get(0), Type.isInt(expected) ? expected : null);
                if (!Type.isInt(t)) {
                    if (!Type.isError(t)) {
                        ck.diags.error(Code.E0203, args.get(0).span(), "isqrt() needs an integer, found " + t,
                            Type.isFloat(t) ? "for a float, use sqrt" : null);
                    }
                    return Type.ERROR;
                }
                return t;
            }
            case COUNT_ONES, LEADING_ZEROS, TRAILING_ZEROS -> {
                if (!arity(c, 1)) return Type.I64;
                Type t = ck.value(args.get(0), null);
                if (!Type.isInt(t) && !Type.isError(t)) {
                    ck.diags.error(Code.E0203, args.get(0).span(), b.name + "() needs an integer, found " + t);
                }
                return Type.I64;
            }
            case ROTL, ROTR -> {
                if (!arity(c, 2)) return Type.ERROR;
                ck.noMut(args.get(0), args.get(1));
                Type t = ck.expr(args.get(0).expr(), Type.isInt(expected) ? expected : null);
                Type n = ck.expr(args.get(1).expr(), Type.I64);
                if (Type.isError(t) || Type.isError(n)) return Type.ERROR;
                if (!Type.isInt(t)) return ck.error(Code.E0203, args.get(0).span(), b.name + "() needs an integer to rotate, found " + t);
                if (!Type.isInt(n)) {
                    return ck.error(Code.E0203, args.get(1).span(), b.name + "() needs an integer number of bits, found " + n);
                }
                return t;
            }
            case IS_DIGIT, IS_ALPHA, IS_ALNUM, IS_SPACE, IS_UPPER, IS_LOWER, IS_HEX_DIGIT, IS_PUNCT -> {
                // A u8 byte is ASCII; a u32 is a code point (of chars(s), or a literal such as 'é'), classed by Unicode.
                if (!arity(c, 1)) return Type.BOOL;
                Expr e = args.get(0).expr();
                Type t = ck.value(args.get(0), codePointLiteral(e) ? Type.U32 : Type.U8);
                if (!t.equals(Type.U8) && !t.equals(Type.U32) && !Type.isError(t)) {
                    ck.diags.error(Code.E0201, args.get(0).span(), b.name + "() needs a u8 byte or a u32 code point, found " + t,
                        Type.isInt(t) ? "convert it: " + b.name + "(u8(" + ck.exprText(e) + ")) for a byte, or " + b.name + "(u32("
                            + ck.exprText(e) + ")) for a code point"
                            : t instanceof Type.Str ? "pass one byte, s[i], or go through the characters: for ch in chars(s) { }" : null);
                }
                return Type.BOOL;
            }
            case TO_UPPER, TO_LOWER -> {
                if (!arity(c, 1)) return Type.ERROR;
                ck.noMut(args.get(0));
                Expr e = args.get(0).expr();
                Type t = ck.expr(e, Checker.isUntyped(e) ? (codePointLiteral(e) ? Type.U32 : Type.U8) : null);
                if (Type.isError(t)) return t;
                if (!t.equals(Type.U8) && !t.equals(Type.U32) && !(t instanceof Type.Str)) {
                    return ck.error(Code.E0201, args.get(0).span(), b.name + "() needs a u8 byte, a u32 code point or a str, found " + t);
                }
                return t;
            }
            case CONTAINS, INDEX_OF, LAST_INDEX_OF -> {
                Type ret = b == Builtin.CONTAINS ? Type.BOOL : Type.I64;
                boolean from = b == Builtin.INDEX_OF && args.size() == 3;
                if (!from && !arity(c, 2)) return ret;
                Type t = readArg(args.get(0));
                if (b == Builtin.CONTAINS && (t instanceof Type.MapT || t instanceof Type.SetT)) {
                    keyArg(b, args.get(1), t instanceof Type.MapT mt ? mt.key() : ((Type.SetT) t).elem());
                    return ret;
                }
                if (t instanceof Type.DequeT dq) {
                    if (b != Builtin.CONTAINS) {
                        for (int i = 1; i < args.size(); i++) ck.expr(args.get(i).expr(), null);
                        return ck.error(Code.E0203, args.get(0).span(), b.name + "() needs an array, list or str, found " + t,
                            "a deque says whether it holds a value, contains(q, x), and is read by position, q[i]");
                    }
                    keyArg(b, args.get(1), dq.elem());
                    return ret;
                }
                needleArg(b, t, args, "what it looks for", "looks for an element");
                if (from) indexArg(b, args.get(2));
                return ret;
            }
            case COUNT -> {
                if (args.size() == 1) {
                    ck.diags.error(Code.E0204, c.span, "count() takes 2 argument(s) but 1 were given",
                        "count(xs, x) counts the occurrences of x; the number of elements or bytes is len("
                            + ck.exprText(args.get(0).expr()) + ")");
                    ck.expr(args.get(0).expr(), null);
                    return Type.I64;
                }
                if (!arity(c, 2)) return Type.I64;
                needleArg(b, readArg(args.get(0)), args, "what it counts", "counts elements");
                return Type.I64;
            }
            case STARTS_WITH, ENDS_WITH, STRIP_PREFIX, STRIP_SUFFIX -> {
                boolean strip = b == Builtin.STRIP_PREFIX || b == Builtin.STRIP_SUFFIX;
                if (!arity(c, 2)) return strip ? Type.ERROR : Type.BOOL;
                Type t = textArg(b, args.get(0));
                textPattern(b, args.get(1), b == Builtin.STARTS_WITH || b == Builtin.STRIP_PREFIX ? "the prefix" : "the suffix");
                return strip ? t : Type.BOOL;
            }
            case SLICE -> {
                if (!arity(c, 3)) return Type.ERROR;
                Type t = ck.value(args.get(0), null);
                for (int i = 1; i < 3; i++) indexArg(b, args.get(i));
                if (Type.isError(t)) return t;
                if (t instanceof Type.ArrayT a) return new Type.ListT(a.elem(), a.len());
                if (t instanceof Type.Str || t instanceof Type.ListT) return t;
                return ck.error(Code.E0203, args.get(0).span(), "slice() needs a str, list or array, found " + t);
            }
            case TRIM, TRIM_START, TRIM_END, CAPITALIZE, COLLAPSE_SPACE -> {
                if (!arity(c, 1)) return Type.ERROR;
                return textArg(b, args.get(0));
            }
            case IS_INT, IS_FLOAT, IS_UTF8, CHAR_COUNT -> {
                Type ret = b == Builtin.CHAR_COUNT ? Type.I64 : Type.BOOL;
                if (!arity(c, 1)) return ret;
                textArg(b, args.get(0));
                return ret;
            }
            case PARSE_I64, PARSE_F64, PARSE_DATE, PARSE_DATETIME -> {
                Type ret = optionOf(b == Builtin.PARSE_F64 ? Type.F64 : Type.I64);
                if (b == Builtin.PARSE_I64 && args.size() == 2) {
                    textArg(b, args.get(0));
                    intArg(b, args.get(1), "the base");
                    return ret;
                }
                if (!arity(c, 1)) return ret;
                textArg(b, args.get(0));
                return ret;
            }
            case SPLIT, WORDS -> {
                if (b == Builtin.SPLIT && args.size() == 1) {
                    ck.diags.error(Code.E0204, c.span, "split() takes 2 argument(s) but 1 were given",
                        "split(s, sep) needs a separator; to split on whitespace, use words(" + ck.exprText(args.get(0).expr()) + ")");
                    ck.expr(args.get(0).expr(), null);
                    return Type.ERROR;
                }
                if (!arity(c, b == Builtin.SPLIT ? 2 : 1)) return Type.ERROR;
                Type text = textArg(b, args.get(0));
                if (b == Builtin.SPLIT) textPattern(b, args.get(1), "the separator");
                if (ck.ctx.pieces == c) {
                    // Each piece is a str of the capacity of the text, which no piece can outgrow. The list
                    // type is nominal: the loop never builds it.
                    return text instanceof Type.Str s ? new Type.ListT(s, s.cap() < 0 ? s.cap() : s.cap() + 1) : Type.ERROR;
                }
                Type stored = storedType(c, b, expected);
                if (text instanceof Type.Str s && stored instanceof Type.ListT l && l.elem() instanceof Type.Str piece) {
                    warnSplitFit(c, b, s, l, piece);
                }
                return stored;
            }
            case CHARS -> {
                if (!arity(c, 1)) return Type.ERROR;
                Type text = textArg(b, args.get(0));
                if (ck.ctx.pieces == c) {
                    // One code point at a time; the list type is nominal, as for split in a loop.
                    return text instanceof Type.Str s ? new Type.ListT(Type.U32, s.cap() < 0 ? s.cap() : s.cap() + 1) : Type.ERROR;
                }
                return storedType(c, b, expected);
            }
            case PUSH_CHAR -> {
                if (!arity(c, 2)) return Type.VOID;
                strTarget(b, args.get(0), ", c)");
                Arg v = args.get(1);
                Type vt = ck.value(v, Type.U32);
                if (!Type.isInt(vt) && !Type.isError(vt)) {
                    ck.diags.error(Code.E0201, v.span(), "push_char() needs a code point, an integer, found " + vt,
                        vt instanceof Type.Str ? "to add text, use append(mut s, " + ck.exprText(v.expr()) + ")" : null);
                }
                return Type.VOID;
            }
            case SLICE_CHARS -> {
                if (!arity(c, 3)) return Type.ERROR;
                Type t = textArg(b, args.get(0));
                for (int i = 1; i < 3; i++) indexArg(b, args.get(i));
                return t;
            }
            case SPLIT_CSV -> {
                if (args.size() != 1 && !arity(c, 2)) return Type.ERROR;
                textArg(b, args.get(0));
                if (args.size() == 2) byteArg(b, args.get(1), "the separator");
                return storedType(c, b, expected);
            }
            case TRY_SPLIT, TRY_WORDS, TRY_SPLIT_CSV -> {
                boolean split = b == Builtin.TRY_SPLIT;
                boolean csv = b == Builtin.TRY_SPLIT_CSV;
                if (!(csv && args.size() == 2) && !arity(c, split || csv ? 3 : 2)) return Type.BOOL;
                Arg target = args.get(0);
                Type t = mutArg(target, b.name + "() fills its first argument", "write " + b.name + "(mut " + ck.exprText(target.expr()) + ", ...)");
                if (!Type.isError(t) && !(t instanceof Type.ListT l && l.elem() instanceof Type.Str)) {
                    ck.diags.error(Code.E0203, target.span(), b.name + "() fills a list of str, found " + t,
                        "declare one: var parts: list[str[32]; 16] = [];");
                }
                textArg(b, args.get(1));
                if (split) textPattern(b, args.get(2), "the separator");
                if (csv && args.size() == 3) byteArg(b, args.get(2), "the separator");
                return Type.BOOL;
            }
            case JOIN -> {
                if (!arity(c, 2)) return Type.ERROR;
                Type t = ck.value(args.get(0), null);
                if (!Type.isError(t) && !((t instanceof Type.ArrayT || t instanceof Type.ListT) && Type.elementOf(t) instanceof Type.Str)) {
                    ck.diags.error(Code.E0203, args.get(0).span(), "join() needs an array or list of str, found " + t);
                }
                textPattern(b, args.get(1), "the separator");
                return storedType(c, b, expected);
            }
            case REPLACE -> {
                if (!arity(c, 3)) return Type.ERROR;
                textArg(b, args.get(0));
                textPattern(b, args.get(1), "what it replaces");
                textPattern(b, args.get(2), "the replacement");
                return storedType(c, b, expected);
            }
            case SORT, REVERSE, NEXT_PERMUTATION -> {
                Type ret = b == Builtin.NEXT_PERMUTATION ? Type.BOOL : Type.VOID;
                if (!arity(c, 1)) return ret;
                sequenceArg(c, args.get(0));
                return ret;
            }
            case ANY, ALL, COUNT_IF, FIND_INDEX -> {
                Type ret = b == Builtin.ANY || b == Builtin.ALL ? Type.BOOL : Type.I64;
                if (!arity(c, 2)) return ret;
                Arg xs = args.get(0);
                Type t = readArg(xs);
                if (!(t instanceof Type.ArrayT) && !(t instanceof Type.ListT)) {
                    if (!Type.isError(t)) {
                        ck.diags.error(Code.E0203, xs.span(), b.name + "() needs an array or list, found " + t,
                            t instanceof Type.Str ? "go through the bytes with a loop: for c in s { }" : null);
                    }
                    return ret;
                }
                fnArg(c, args.get(1), new Type.FnT(List.of(Type.elementOf(t)), Type.BOOL));
                return ret;
            }
            case SORT_BY_KEY -> {
                if (!arity(c, 2)) return Type.VOID;
                Arg xs = args.get(0);
                Type t = mutArg(xs, "sort_by_key() modifies its first argument", "write sort_by_key(mut " + ck.exprText(xs.expr()) + ", key)");
                if (!(t instanceof Type.ListT) && !(t instanceof Type.ArrayT)) {
                    if (!Type.isError(t)) ck.diags.error(Code.E0203, xs.span(), "sort_by_key() needs a list or array, found " + t);
                    return Type.VOID;
                }
                Type elem = Type.elementOf(t);
                Type key = resultOfFnArg(args.get(1));
                fnArg(c, args.get(1), new Type.FnT(List.of(elem), key == null || key instanceof Type.Void ? Type.I64 : key));
                return Type.VOID;
            }
            case HEAP_PUSH, HEAP_POP -> {
                int given = b == Builtin.HEAP_PUSH ? 2 : 1;
                if (args.size() != given && args.size() != given + 1) {
                    ck.diags.error(Code.E0204, c.span, b.name + "() takes " + given + " or " + (given + 1) + " argument(s) but "
                        + args.size() + " were given", "signature: " + b.signature + (b == Builtin.HEAP_PUSH
                            ? ", or heap_push(mut heap, x, before)" : ", or heap_pop(mut heap, before)"));
                    for (Arg a : args) ck.expr(a.expr(), null);
                    return b == Builtin.HEAP_PUSH ? Type.VOID : Type.ERROR;
                }
                Arg xs = args.get(0);
                Type t = mutArg(xs, b.name + "() modifies its first argument", "write " + b.name + "(mut " + ck.exprText(xs.expr())
                    + (b == Builtin.HEAP_PUSH ? ", x)" : ")"));
                Type ret = b == Builtin.HEAP_PUSH ? Type.VOID : Type.ERROR;
                if (!(t instanceof Type.ListT lt)) {
                    if (!Type.isError(t)) {
                        ck.diags.error(Code.E0203, xs.span(), b.name + "() needs a list, found " + t,
                            t instanceof Type.ArrayT ? "a heap grows and shrinks; keep it in a list[T; N]" : null);
                    }
                    for (int i = 1; i < args.size(); i++) if (!args.get(i).mut()) ck.expr(args.get(i).expr(), null);
                    return ret;
                }
                Type elem = lt.elem();
                if (b == Builtin.HEAP_PUSH) {
                    Arg v = args.get(1);
                    ck.noMut(v);
                    ck.requireAssignable(v.expr(), ck.expr(v.expr(), elem), elem);
                }
                if (args.size() == given + 1) fnArg(c, args.get(given), new Type.FnT(List.of(elem, elem), Type.BOOL));
                return b == Builtin.HEAP_PUSH ? Type.VOID : elem;
            }
            case RETAIN, SORT_BY -> {
                if (!arity(c, 2)) return Type.VOID;
                Arg xs = args.get(0);
                Type t = mutArg(xs, c.name + "() modifies its first argument",
                    "write " + c.name + "(mut " + ck.exprText(xs.expr()) + ", " + (b == Builtin.RETAIN ? "keep" : "before") + ")");
                boolean ok = t instanceof Type.ListT || b == Builtin.SORT_BY && t instanceof Type.ArrayT;
                if (!ok) {
                    if (!Type.isError(t)) {
                        ck.diags.error(Code.E0203, xs.span(), c.name + "() needs a " + (b == Builtin.RETAIN ? "list" : "list or array")
                            + ", found " + t, t instanceof Type.ArrayT ? "an array has a fixed length; copy the elements to keep "
                                + "into a list[T; N]" : null);
                    }
                    return Type.VOID;
                }
                Type elem = Type.elementOf(t);
                fnArg(c, args.get(1), new Type.FnT(b == Builtin.RETAIN ? List.of(elem) : List.of(elem, elem), Type.BOOL));
                return Type.VOID;
            }
            case DEDUP, UNIQUE -> {
                if (!arity(c, 1)) return Type.VOID;
                collectionArg(c, args.get(0));
                return Type.VOID;
            }
            case INSERT -> {
                Type keyed = args.isEmpty() ? null : keyedArg(c, args.get(0));
                if (keyed instanceof Type.MapT mt) {
                    if (!arity(c, 3)) return Type.VOID;
                    keyArg(b, args.get(1), mt.key());
                    keyArg(b, args.get(2), mt.value());
                    return Type.VOID;
                }
                if (keyed instanceof Type.SetT st) {
                    if (!arity(c, 2)) return Type.VOID;
                    keyArg(b, args.get(1), st.elem());
                    return Type.VOID;
                }
                if (!arity(c, 3)) return Type.VOID;
                Type t = collectionArg(c, args.get(0));
                indexArg(b, args.get(1));
                elementArg(args.get(2), t);
                return Type.VOID;
            }
            case REMOVE -> {
                Type keyed = args.isEmpty() ? null : keyedArg(c, args.get(0));
                if (keyed != null) {
                    if (!arity(c, 2)) return Type.BOOL;
                    keyArg(b, args.get(1), keyed instanceof Type.MapT mt ? mt.key() : ((Type.SetT) keyed).elem());
                    return Type.BOOL;
                }
                if (!arity(c, 2)) return Type.ERROR;
                Type t = collectionArg(c, args.get(0));
                indexArg(b, args.get(1));
                return Type.isError(t) ? Type.ERROR : Type.elementOf(t);
            }
            case COMPARE -> {
                if (arity(c, 2)) ck.sameTwo(c, b, null, t -> true, "values", null);
                return Type.I64;
            }
            case KEYS, VALUES -> {
                if (!arity(c, 1)) return Type.ERROR;
                Type t = readArg(args.get(0));
                if (t instanceof Type.MapT mt) return new Type.ListT(b == Builtin.KEYS ? mt.key() : mt.value(), mt.cap());
                if (!Type.isError(t)) {
                    ck.diags.error(Code.E0203, args.get(0).span(), b.name + "() needs a map, found " + t,
                        t instanceof Type.SetT ? "a set is already its keys: for x in s { }, or list[T; N](...) is not needed"
                            : null);
                }
                return Type.ERROR;
            }
            case DAYS_FROM_DATE, WEEKDAY, DAYS_IN_MONTH, ADD_MONTHS, IS_LEAP_YEAR -> {
                Type ret = b == Builtin.IS_LEAP_YEAR ? Type.BOOL : Type.I64;
                if (!arity(c, b == Builtin.DAYS_FROM_DATE ? 3 : b == Builtin.WEEKDAY || b == Builtin.IS_LEAP_YEAR ? 1 : 2)) return ret;
                for (Arg a : args) i64Arg(b, a);
                return ret;
            }
            case DATE_FROM_DAYS -> {
                if (!arity(c, 1)) return Type.ERROR;
                i64Arg(b, args.get(0));
                return new Type.TupleT(List.of(Type.I64, Type.I64, Type.I64));
            }
            case HASH -> {
                if (arity(c, 1)) bytesArg(b, args.get(0));
                return Type.U64;
            }
            case VARIANTS -> {
                return variantsOf(c);
            }
            case GET_OR -> {
                if (!arity(c, 3)) return Type.ERROR;
                Type t = ck.value(args.get(0), null);
                if (!(t instanceof Type.MapT mt)) {
                    for (int i = 1; i < 3; i++) ck.expr(args.get(i).expr(), null);
                    if (!Type.isError(t)) {
                        ck.diags.error(Code.E0203, args.get(0).span(), "get_or() needs a map, found " + t,
                            Type.elementOf(t) != null ? "for a position, check it first: if i < len(xs) then xs[i] else d" : null);
                    }
                    return Type.ERROR;
                }
                keyArg(b, args.get(1), mt.key());
                keyArg(b, args.get(2), mt.value());
                return mt.value();
            }
            case CONCAT -> {
                boolean asText = ck.ctx.text == c;
                for (Arg a : args) printable(a);
                return formatted(c, b, expected, asText);
            }
            case FIXED -> {
                boolean asText = ck.ctx.text == c;
                if (!arity(c, 2)) return Type.ERROR;
                Type x = ck.value(args.get(0), Type.F64);
                if (!Type.isFloat(x) && !Type.isError(x)) {
                    ck.diags.error(Code.E0201, args.get(0).span(), "fixed() needs an f32 or f64, found " + x,
                        Type.isInt(x) ? "convert it: fixed(f64(" + ck.exprText(args.get(0).expr()) + "), "
                            + ck.exprText(args.get(1).expr()) + "), or pad an integer with pad_left(n, width, '0')" : null);
                }
                intArg(b, args.get(1), "the number of decimals");
                return formatted(c, b, expected, asText);
            }
            case TO_BASE, GROUP_DIGITS -> {
                boolean asText = ck.ctx.text == c;
                if (!arity(c, 2)) return Type.ERROR;
                Type n = ck.value(args.get(0), Type.I64);
                if (!Type.isInt(n) && !Type.isError(n)) {
                    ck.diags.error(Code.E0201, args.get(0).span(), b.name + "() needs an integer, found " + n,
                        Type.isFloat(n) ? "convert it: " + b.name + "(i64(" + ck.exprText(args.get(0).expr()) + "), "
                            + ck.exprText(args.get(1).expr()) + ")" : null);
                }
                if (b == Builtin.TO_BASE) intArg(b, args.get(1), "the base");
                else textPattern(b, args.get(1), "the separator");
                return formatted(c, b, expected, asText);
            }
            case PAD_LEFT, PAD_RIGHT, PAD_CENTER -> {
                boolean asText = ck.ctx.text == c;
                if (!arity(c, 3)) return Type.ERROR;
                Arg v = args.get(0);
                ck.noMut(v);
                warnCharLiteral(v);
                Expr outer = ck.ctx.text;
                ck.ctx.text = v.expr();
                Type vt = ck.expr(v.expr(), null);
                ck.ctx.text = outer;
                if (!Type.isNumeric(vt) && !Type.isBool(vt) && !(vt instanceof Type.Str) && !Type.isError(vt)) {
                    ck.diags.error(Code.E0203, v.span(), b.name + "() pads a number, bool or str, found " + vt,
                        vt instanceof Type.Void ? null : "pad one field or element, or append the value to a str first");
                }
                intArg(b, args.get(1), "the width");
                Arg fill = args.get(2);
                Type ft = ck.value(fill, Type.U8);
                if (!ft.equals(Type.U8) && !Type.isError(ft)) {
                    ck.diags.error(Code.E0201, fill.span(), b.name + "() fills with one u8 byte, found " + ft,
                        ft instanceof Type.Str ? "write a character: ' ' or '0'" : "convert it: u8(" + ck.exprText(fill.expr()) + ")");
                }
                return formatted(c, b, expected, asText);
            }
            case ASSERT_EQ -> {
                // assert_eq(a, b); on its own is an assert statement (AstBuilder); anything else gets here.
                if (!arity(c, 2)) return Type.VOID;
                for (Arg a : args) {
                    ck.noMut(a);
                    ck.expr(a.expr(), null);
                }
                if (!args.get(0).mut() && !args.get(1).mut()) {
                    ck.diags.error(Code.E0201, c.span, "assert_eq() is a statement of its own and has no value",
                        "write it on its own line: assert_eq(" + ck.exprText(args.get(0).expr()) + ", "
                            + ck.exprText(args.get(1).expr()) + ");");
                }
                return Type.ERROR;
            }
            case UNWRAP_OR -> {
                if (!arity(c, 2)) return Type.ERROR;
                ck.noMut(args.get(0), args.get(1));
                Type t = ck.expr(args.get(0).expr(), null);
                Type inner = ck.successType(t);
                if (inner == null) {
                    ck.expr(args.get(1).expr(), null);
                    if (!Type.isError(t)) {
                        ck.diags.error(Code.E0203, args.get(0).span(), "unwrap_or() needs an Option or a Result, found " + t,
                            "for a map, use get_or(m, key, default)");
                    }
                    return Type.ERROR;
                }
                Type d = ck.expr(args.get(1).expr(), inner);
                if (!Type.isError(d)) ck.requireAssignable(args.get(1).expr(), d, inner);
                return inner;
            }
            case IS_SOME, IS_NONE, IS_OK, IS_ERR -> {
                if (!arity(c, 1)) return Type.BOOL;
                Type t = ck.value(args.get(0), null);
                int want = b == Builtin.IS_SOME || b == Builtin.IS_NONE ? 1 : 2;
                if (!Type.isError(t) && ck.fallible(t) != want) {
                    String other = switch (b) {
                        case IS_SOME -> "is_ok";
                        case IS_NONE -> "is_err";
                        case IS_OK -> "is_some";
                        default -> "is_none";
                    };
                    ck.diags.error(Code.E0203, args.get(0).span(), b.name + "() needs " + (want == 1 ? "an Option" : "a Result")
                        + ", found " + t, ck.fallible(t) != 0 ? "for " + (want == 1 ? "a Result" : "an Option") + ", use " + other + "()"
                            : null);
                }
                return Type.BOOL;
            }
            case VARIANT_NAME -> {
                boolean asText = ck.ctx.text == c;
                if (!arity(c, 1)) return Type.ERROR;
                Type t = ck.value(args.get(0), null);
                if (!(t instanceof Type.EnumT) && !Type.isError(t)) {
                    ck.diags.error(Code.E0203, args.get(0).span(), "variant_name() needs an enum value, found " + t,
                        "for the text of any other value, append it: var s: str[32] = \"\"; append(mut s, "
                            + ck.exprText(args.get(0).expr()) + ");");
                }
                return formatted(c, b, expected, asText);
            }
            case TO_JSON -> {
                boolean asText = ck.ctx.text == c;
                if (!arity(c, 1)) return Type.ERROR;
                Type t = ck.value(args.get(0), null);
                Checker.readInPlace(args.get(0).expr());
                if (!Type.isError(t) && (Checker.hasFunction(t) || Type.hasTypeVar(t) || Type.hasAnyCapacity(t))) {
                    return ck.error(Code.E0201, args.get(0).span(), "to_json() writes values of types with JSON forms, and " + t + " has none",
                        "JSON holds no functions, and the type needs constant capacities and no type parameters");
                }
                return formatted(c, b, expected, asText);
            }
            case PARSE_VARIANT -> {
                if (!arity(c, 1)) return Type.ERROR;
                textArg(b, args.get(0));
                Type want = ck.successType(expected);
                if (ck.fallible(expected) != 1 || !(want instanceof Type.EnumT et)) {
                    return ck.error(Code.E0201, c.span, "parse_variant() takes its enum type from the Option<E> it is stored in",
                        "store it in a variable of that type: let c: Option<Color> = parse_variant(text);");
                }
                for (Variant v : et.decl().variants) {
                    if (!v.payload.isEmpty()) {
                        return ck.error(Code.E0203, c.span, "parse_variant() needs an enum whose variants carry no values, but `"
                            + et.decl().name + "." + v.name + "` carries " + v.payload.size(),
                            "match the name yourself: if text == \"" + v.name + "\" { ... }");
                    }
                }
                return expected;
            }
            case FROM_JSON -> {
                if (!arity(c, 1)) return Type.ERROR;
                textArg(b, args.get(0));
                Type want = ck.successType(expected);
                if (ck.fallible(expected) != 1 || want == null) {
                    return ck.error(Code.E0201, c.span, "from_json() takes its type from the Option<T> it is stored in",
                        "store it in a variable of that type: let cfg: Option<Config> = from_json(text);");
                }
                if (Checker.hasFunction(want) || Type.hasTypeVar(want) || Type.hasAnyCapacity(want)) {
                    return ck.error(Code.E0201, c.span, "from_json() makes values of types with JSON forms, and " + want + " has none",
                        "JSON holds no functions, and the type needs constant capacities and no type parameters");
                }
                return expected;
            }
            case RE_MATCH, RE_FIND -> {
                boolean from = b == Builtin.RE_FIND && args.size() == 3;
                if (!from && !arity(c, 2)) return Type.ERROR;
                textArg(b, args.get(0));
                Type pt = regexArg(b, args.get(1));
                if (from) indexArg(b, args.get(2));
                if (Type.isError(pt)) return b == Builtin.RE_MATCH ? Type.BOOL : Type.ERROR;
                return b == Builtin.RE_MATCH ? Type.BOOL : optionOf(new Type.TupleT(List.of(Type.I64, Type.I64)));
            }
            case RE_GROUP -> {
                if (!arity(c, 2)) return Type.I64;
                regexArg(b, args.get(0));
                textArg(b, args.get(1));
                if (args.get(0).expr() instanceof StrLit lit && args.get(1).expr() instanceof StrLit name) {
                    try {
                        alang.interp.Regex.Program prog = alang.interp.Regex.compile(lit.value, lit.value.length, false);
                        if (prog.group(name.value, name.value.length) < 0) {
                            ck.diags.error(Code.E0202, name.span, "this pattern has no group named " + ck.exprText(name),
                                "name a group (?<" + new String(name.value, java.nio.charset.StandardCharsets.UTF_8) + ">...)");
                        }
                    } catch (alang.interp.Regex.BadPattern e) {
                        // reported by regexArg
                    }
                }
                return Type.I64;
            }
            case RE_CAPTURES -> {
                boolean from = args.size() == 3;
                if (!from && !arity(c, 2)) return Type.ERROR;
                textArg(b, args.get(0));
                regexArg(b, args.get(1));
                if (from) indexArg(b, args.get(2));
                Type want = ck.successType(expected);
                if (ck.fallible(expected) != 1 || !(want instanceof Type.ListT lt && lt.elem() instanceof Type.Str st)
                    || lt.cap() < 0 || st.cap() < 0) {
                    return ck.error(Code.E0201, c.span, "re_captures() takes its type from the Option<list[str[K]; M]> it is stored in",
                        "store it in a variable of that type, with room for the match and each group: let m: Option<list[str[32]; 3]> = "
                            + ck.exprText(c) + ";");
                }
                if (args.get(1).expr() instanceof StrLit lit) {
                    int groups = groupsOf(lit);
                    if (groups >= 0 && groups + 1 > lt.cap()) {
                        return ck.error(Code.E0202, lit.span, "this pattern has " + groups + " group(s) that capture, and with the whole "
                                + "match they need a list of capacity " + (groups + 1) + ", but " + lt + " holds " + lt.cap(),
                            "store it in an Option<list[" + st + "; " + (groups + 1) + "]>, or make a group that only groups "
                                + "capture nothing: (?:...)");
                    }
                }
                return expected;
            }
            case OK_OR -> {
                if (!arity(c, 2)) return Type.ERROR;
                ck.noMut(args.get(0), args.get(1));
                Type t = ck.expr(args.get(0).expr(), null);
                Type want = ck.fallible(expected) == 2 ? expected : null;
                Type wantErr = want == null ? null : ((Type.EnumT) want).decl().variants.get(1).payload.get(0);
                Type e = ck.expr(args.get(1).expr(), wantErr);
                if (Type.isError(t) || Type.isError(e)) return Type.ERROR;
                if (ck.fallible(t) != 1) {
                    return ck.error(Code.E0203, args.get(0).span(), "ok_or() needs an Option, found " + t,
                        ck.fallible(t) == 2 ? "it is a Result already" : null);
                }
                if (e instanceof Type.Void) return ck.error(Code.E0201, args.get(1).span(), "ok_or() needs an error value, found a call that returns nothing");
                Type inner = ck.successType(t);
                if (want != null && Type.assignable(inner, ck.successType(want)) && Type.assignable(e, wantErr)) return want;
                return resultOf(inner, e);
            }
            case OK -> {
                if (!arity(c, 1)) return Type.ERROR;
                ck.noMut(args.get(0));
                Type t = ck.expr(args.get(0).expr(), null);
                if (Type.isError(t)) return Type.ERROR;
                if (ck.fallible(t) != 2) {
                    return ck.error(Code.E0203, args.get(0).span(), "ok() needs a Result, found " + t,
                        ck.fallible(t) == 1 ? "it is an Option already" : null);
                }
                Type inner = ck.successType(t);
                if (ck.fallible(expected) == 1 && Type.assignable(inner, ck.successType(expected))) return expected;
                return optionOf(inner);
            }
            case RE_REPLACE, RE_SPLIT -> {
                if (!arity(c, b == Builtin.RE_REPLACE ? 3 : 2)) return Type.ERROR;
                textArg(b, args.get(0));
                regexArg(b, args.get(1));
                if (b == Builtin.RE_REPLACE) textPattern(b, args.get(2), "the replacement");
                return storedType(c, b, expected);
            }
            case SPLIT_ONCE -> {
                if (!arity(c, 2)) return Type.ERROR;
                Type t = textArg(b, args.get(0));
                textPattern(b, args.get(1), "the separator");
                if (Type.isError(t)) return Type.ERROR;
                // Stored as an Option of two wider strs, the pieces are made with those capacities: an Option's payload
                // does not widen on its own.
                Type want = ck.successType(expected);
                if (ck.fallible(expected) == 1 && want instanceof Type.TupleT tt && tt.elems().size() == 2
                    && tt.elems().stream().allMatch(e -> e instanceof Type.Str st && st.cap() >= ((Type.Str) t).cap())) {
                    return expected;
                }
                return optionOf(new Type.TupleT(List.of(t, t)));
            }
            case REPEAT -> {
                boolean asText = ck.ctx.text == c;
                if (!arity(c, 2)) return Type.ERROR;
                textPattern(b, args.get(0), "what it repeats");
                intArg(b, args.get(1), "the count");
                return formatted(c, b, expected, asText);
            }
            case MIN_BY, MAX_BY -> {
                if (!arity(c, 2)) return Type.ERROR;
                Arg xs = args.get(0);
                Type t = readArg(xs);
                if (!(t instanceof Type.ArrayT) && !(t instanceof Type.ListT)) {
                    ck.expr(args.get(1).expr(), null);
                    if (!Type.isError(t)) ck.diags.error(Code.E0203, xs.span(), b.name + "() needs an array or list, found " + t);
                    return Type.ERROR;
                }
                Type elem = Type.elementOf(t);
                fnArg(c, args.get(1), new Type.FnT(List.of(elem, elem), Type.BOOL));
                return elem;
            }
            case SWAP -> {
                if (args.size() == 2 && (args.get(1).mut() || !args.get(0).mut())) {
                    Type[] ts = new Type[2];
                    for (int i = 0; i < 2; i++) {
                        ts[i] = mutArg(args.get(i), "swap() modifies both of its arguments", "write swap(mut "
                            + ck.exprText(args.get(0).expr()) + ", mut " + ck.exprText(args.get(1).expr()) + ")");
                    }
                    if (!Type.isError(ts[0]) && !Type.isError(ts[1]) && !ts[0].equals(ts[1])) {
                        ck.diags.error(Code.E0201, c.span, "swap() needs two values of the same type, found " + ts[0] + " and " + ts[1]);
                    }
                    return Type.VOID;
                }
                if (!arity(c, 3)) return Type.VOID;
                sequenceArg(c, args.get(0));
                indexArg(b, args.get(1));
                indexArg(b, args.get(2));
                return Type.VOID;
            }
            case UNION, INTERSECTION, DIFFERENCE -> {
                if (!arity(c, 2)) return Type.ERROR;
                Type[] ts = new Type[2];
                for (int i = 0; i < 2; i++) {
                    ck.noMut(args.get(i));
                    ts[i] = ck.expr(args.get(i).expr(), i == 1 && ts[0] instanceof Type.SetT ? ts[0] : null);
                    Checker.readInPlace(args.get(i).expr());
                    if (!(ts[i] instanceof Type.SetT) && !Type.isError(ts[i])) {
                        ck.diags.error(Code.E0203, args.get(i).span(), b.name + "() needs two sets, found " + ts[i],
                            ts[i] instanceof Type.MapT ? "for the keys of a map, build a set: insert(mut s, k) for each key" : null);
                        ts[i] = Type.ERROR;
                    }
                }
                if (Type.isError(ts[0]) || Type.isError(ts[1])) return Type.ERROR;
                Type.SetT a = (Type.SetT) ts[0];
                Type.SetT bt = (Type.SetT) ts[1];
                if (!a.elem().equals(bt.elem())) {
                    return ck.error(Code.E0201, c.span, b.name + "() needs two sets of the same element type, found " + a + " and " + bt);
                }
                return a;
            }
            case MIN_INDEX, MAX_INDEX -> {
                if (!arity(c, 1)) return Type.I64;
                numbersArg(b, args.get(0));
                return Type.I64;
            }
            case IS_SORTED -> {
                if (!arity(c, 1)) return Type.BOOL;
                Type t = readArg(args.get(0));
                if (Type.elementOf(t) == null && !Type.isError(t)) {
                    ck.diags.error(Code.E0203, args.get(0).span(), "is_sorted() needs a list, array or str, found " + t,
                        t instanceof Type.SetT || t instanceof Type.MapT ? "a set or map is always in order" : null);
                }
                return Type.BOOL;
            }
            case BINARY_SEARCH, LOWER_BOUND, UPPER_BOUND -> {
                if (!arity(c, 2)) return Type.I64;
                Type t = readArg(args.get(0));
                ck.noMut(args.get(1));
                if (t instanceof Type.ArrayT || t instanceof Type.ListT) {
                    Type elem = Type.elementOf(t);
                    Type x = ck.expr(args.get(1).expr(), elem);
                    // A str of any capacity is compared byte by byte, as index_of and contains take it.
                    boolean text = x instanceof Type.Str && elem instanceof Type.Str;
                    if (!Type.isError(x) && !text && !Type.assignable(x, elem)) {
                        ck.diags.error(Code.E0201, args.get(1).span(), b.name + "() looks for an element of type " + elem + ", found " + x);
                    }
                } else {
                    ck.expr(args.get(1).expr(), null);
                    if (!Type.isError(t)) {
                        ck.diags.error(Code.E0203, args.get(0).span(), b.name + "() needs a sorted array or list, found " + t,
                            b == Builtin.BINARY_SEARCH ? (t instanceof Type.Str ? "to find text in a str, use index_of" : null)
                                : t instanceof Type.SetT || t instanceof Type.MapT ? "for a set or map, use floor_key or ceil_key" : null);
                    }
                }
                return Type.I64;
            }
            case EXTEND -> {
                if (!arity(c, 2)) return Type.VOID;
                Arg xs = args.get(0);
                Type t = mutArg(xs, "extend() modifies its first argument", "write extend(mut " + ck.exprText(xs.expr()) + ", "
                    + ck.exprText(args.get(1).expr()) + ")");
                boolean list = t instanceof Type.ListT;
                if (!list && !Type.isError(t)) {
                    ck.diags.error(Code.E0203, xs.span(), "extend() needs a list to add to, found " + t,
                        t instanceof Type.Str ? "to add text to a str, use append(mut s, t)"
                            : t instanceof Type.SetT ? "for two sets, use union(a, b)" : null);
                }
                Arg ys = args.get(1);
                Type yt = ck.value(ys, list ? t : null);
                Checker.readInPlace(ys.expr());
                if (!list) return Type.VOID;
                if (!(yt instanceof Type.ArrayT) && !(yt instanceof Type.ListT)) {
                    if (!Type.isError(yt)) {
                        ck.diags.error(Code.E0203, ys.span(), "extend() adds the elements of an array or list, found " + yt,
                            "for one element, use push(mut " + ck.exprText(xs.expr()) + ", " + ck.exprText(ys.expr()) + ")");
                    }
                    return Type.VOID;
                }
                if (!Type.assignable(Type.elementOf(yt), Type.elementOf(t))) {
                    ck.diags.error(Code.E0201, ys.span(), "extend() needs elements of type " + Type.elementOf(t) + ", found "
                        + Type.elementOf(yt));
                }
                return Type.VOID;
            }
            case FILL -> {
                if (!arity(c, 2)) return Type.VOID;
                elementArg(args.get(1), sequenceArg(c, args.get(0)));
                return Type.VOID;
            }
            case ROTATE -> {
                if (!arity(c, 2)) return Type.VOID;
                sequenceArg(c, args.get(0));
                Type k = ck.value(args.get(1), Type.I64);
                if (!Type.isInt(k) && !Type.isError(k)) {
                    ck.diags.error(Code.E0201, args.get(1).span(), "rotate() needs an integer number of places, found " + k);
                }
                return Type.VOID;
            }
            case GET -> {
                if (!arity(c, 2)) return Type.ERROR;
                Type t = readArg(args.get(0));
                if (!(t instanceof Type.MapT mt)) {
                    ck.expr(args.get(1).expr(), null);
                    if (!Type.isError(t)) {
                        ck.diags.error(Code.E0203, args.get(0).span(), "get() needs a map, found " + t,
                            t instanceof Type.SetT ? "for a set, use contains(s, x)"
                                : Type.elementOf(t) != null ? "for a position, check it first: if i < len(xs) then xs[i] else d" : null);
                    }
                    return Type.ERROR;
                }
                keyArg(b, args.get(1), mt.key());
                return optionOf(mt.value());
            }
            case FIRST_KEY, LAST_KEY, FLOOR_KEY, CEIL_KEY -> {
                boolean probe = b == Builtin.FLOOR_KEY || b == Builtin.CEIL_KEY;
                if (!arity(c, probe ? 2 : 1)) return Type.ERROR;
                Type t = readArg(args.get(0));
                Type kt = t instanceof Type.MapT mt ? mt.key() : t instanceof Type.SetT st ? st.elem() : null;
                if (kt == null) {
                    if (probe) ck.expr(args.get(1).expr(), null);
                    if (!Type.isError(t)) {
                        ck.diags.error(Code.E0203, args.get(0).span(), b.name + "() needs a map or set, found " + t,
                            Type.elementOf(t) == null ? null : probe ? "for a sorted list, use lower_bound(xs, x) or upper_bound(xs, x)"
                                : b == Builtin.FIRST_KEY ? "for a list, check len(xs) > 0 and read xs[0]"
                                : "for a list, check len(xs) > 0 and read xs[len(xs) - 1]");
                    }
                    return Type.ERROR;
                }
                if (probe) keyArg(b, args.get(1), kt);
                return optionOf(kt);
            }
            case COMPLEMENT, TO_BITS -> {
                Type ret = b == Builtin.TO_BITS ? Type.U64 : Type.ERROR;
                if (!arity(c, 1)) return ret;
                ck.noMut(args.get(0));
                Type t = ck.expr(args.get(0).expr(), null);
                Checker.readInPlace(args.get(0).expr());
                if (Type.isError(t)) return ret;
                Integer n = t instanceof Type.SetT st ? Functions.flagCount(st.elem()) : null;
                if (n == null) {
                    ck.diags.error(Code.E0203, args.get(0).span(), b.name + "() needs a set of an enum whose variants carry no values, found " + t,
                        t instanceof Type.SetT ? "keep the values in a set and test them with contains(s, x)" : null);
                    return ret;
                }
                if (b == Builtin.TO_BITS && n > 64) {
                    ck.diags.error(Code.E0203, args.get(0).span(), "to_bits() writes at most 64 flags, and "
                        + ((Type.SetT) t).elem() + " has " + n + " variants", "keep the set itself, or write to_json(s)");
                    return ret;
                }
                return b == Builtin.TO_BITS ? Type.U64 : t;
            }
            case FROM_BITS -> {
                if (!arity(c, 1)) return Type.ERROR;
                ck.noMut(args.get(0));
                Type n = ck.expr(args.get(0).expr(), Type.U64);
                if (!Type.isError(n) && !Type.U64.equals(n)) {
                    ck.diags.error(Code.E0201, args.get(0).span(), "from_bits() needs a u64, found " + n,
                        Type.isInt(n) ? "convert it: from_bits(u64(" + ck.exprText(args.get(0).expr()) + "))" : null);
                }
                Type want = ck.successType(expected);
                Integer count = want instanceof Type.SetT st ? Functions.flagCount(st.elem()) : null;
                if (ck.fallible(expected) != 1 || count == null) {
                    return ck.error(Code.E0201, c.span, "from_bits() takes its type from the Option<set[E]> it is stored in, E an "
                        + "enum whose variants carry no values",
                        "store it in a variable of that type: let p: Option<set[Perm]> = from_bits(n);");
                }
                if (count > 64) {
                    return ck.error(Code.E0203, c.span, "from_bits() reads at most 64 flags, and " + ((Type.SetT) want).elem()
                        + " has " + count + " variants");
                }
                return expected;
            }
            case IS_SUBSET, SYMMETRIC_DIFFERENCE -> {
                Type ret = b == Builtin.IS_SUBSET ? Type.BOOL : Type.ERROR;
                if (!arity(c, 2)) return ret;
                Type[] ts = new Type[2];
                // A literal takes its type from the other set: is_subset([2, 3], s).
                boolean literalFirst = args.get(0).expr() instanceof ArrayLit && !(args.get(1).expr() instanceof ArrayLit);
                for (int k = 0; k < 2; k++) {
                    int i = literalFirst ? 1 - k : k;
                    Type other = ts[1 - i];
                    ck.noMut(args.get(i));
                    ts[i] = ck.expr(args.get(i).expr(), other instanceof Type.SetT ? other : null);
                    Checker.readInPlace(args.get(i).expr());
                    if (!(ts[i] instanceof Type.SetT) && !Type.isError(ts[i])) {
                        ck.diags.error(Code.E0203, args.get(i).span(), b.name + "() needs two sets, found " + ts[i]);
                        ts[i] = Type.ERROR;
                    }
                }
                if (Type.isError(ts[0]) || Type.isError(ts[1])) return ret;
                Type.SetT a = (Type.SetT) ts[0];
                Type.SetT bt = (Type.SetT) ts[1];
                if (!a.elem().equals(bt.elem())) {
                    ck.diags.error(Code.E0201, c.span, b.name + "() needs two sets of the same element type, found " + a + " and " + bt);
                    return ret;
                }
                return b == Builtin.IS_SUBSET ? Type.BOOL : a;
            }
            case FOLD -> {
                if (!arity(c, 3)) return Type.ERROR;
                Arg xs = args.get(0);
                Type t = readArg(xs);
                if (!(t instanceof Type.ArrayT) && !(t instanceof Type.ListT)) {
                    ck.value(args.get(1), null);
                    if (!Type.isError(t)) {
                        ck.diags.error(Code.E0203, xs.span(), "fold() needs an array or list, found " + t,
                            t instanceof Type.Str ? "go through the bytes with a loop: for c in s { }" : null);
                    }
                    return Type.ERROR;
                }
                // The accumulator has the type of what the function returns, which a literal start value takes: fold(xs, "",
                // f) with f returning a str[16]; without a function to go by, the start value's own type.
                Type ret = resultOfFnArg(args.get(2));
                boolean known = ret != null && !Type.isError(ret) && !(ret instanceof Type.Void);
                Type acc = ck.value(args.get(1), known ? ret : expected);
                if (known && !Type.isError(acc) && Type.assignable(acc, ret)) acc = ret;
                if (Type.isError(acc)) return Type.ERROR;
                if (acc instanceof Type.Void) {
                    return ck.error(Code.E0201, args.get(1).span(), "fold() needs a starting value, found a call that returns nothing");
                }
                fnArg(c, args.get(2), new Type.FnT(List.of(acc, Type.elementOf(t)), acc));
                return acc;
            }
            case TRANSFORM -> {
                if (!arity(c, 2)) return Type.ERROR;
                Arg xs = args.get(0);
                Type t = readArg(xs);
                if (!(t instanceof Type.ArrayT) && !(t instanceof Type.ListT)) {
                    if (!Type.isError(t)) {
                        ck.diags.error(Code.E0203, xs.span(), "transform() needs an array or list, found " + t,
                            t instanceof Type.Str ? "for every byte, use a loop: for c in s { push(mut out, f(c)); }" : null);
                    }
                    return Type.ERROR;
                }
                Type elem = Type.elementOf(t);
                Type out = resultOfFnArg(args.get(1));
                if (out instanceof Type.Void) {
                    return ck.error(Code.E0201, args.get(1).span(), "transform() needs a function that returns a value, but `"
                        + ck.exprText(args.get(1).expr()) + "` returns nothing", "for each element, write the loop: for x in "
                        + ck.exprText(xs.expr()) + " { " + ck.exprText(args.get(1).expr()) + "(x); }");
                }
                if (out == null) {
                    fnArg(c, args.get(1), new Type.FnT(List.of(elem), Type.ERROR));
                    return Type.ERROR;
                }
                fnArg(c, args.get(1), new Type.FnT(List.of(elem), out));
                return t instanceof Type.ArrayT at ? new Type.ArrayT(out, at.len()) : new Type.ListT(out, ((Type.ListT) t).cap());
            }
            case ZIP -> {
                if (!arity(c, 2)) return Type.ERROR;
                Type[] ts = new Type[2];
                for (int i = 0; i < 2; i++) {
                    ts[i] = readArg(args.get(i));
                    if (!(ts[i] instanceof Type.ArrayT) && !(ts[i] instanceof Type.ListT) && !Type.isError(ts[i])) {
                        ck.diags.error(Code.E0203, args.get(i).span(), "zip() needs two arrays or lists, found " + ts[i]);
                        ts[i] = Type.ERROR;
                    }
                }
                if (Type.isError(ts[0]) || Type.isError(ts[1])) return Type.ERROR;
                int ca = ts[0] instanceof Type.ArrayT at ? at.len() : ((Type.ListT) ts[0]).cap();
                int cb = ts[1] instanceof Type.ArrayT at ? at.len() : ((Type.ListT) ts[1]).cap();
                // A `_` (negative) is known only in each instance, which is checked again with it.
                int cap = ca < 0 ? ca : cb < 0 ? cb : Math.min(ca, cb);
                return new Type.ListT(new Type.TupleT(List.of(Type.elementOf(ts[0]), Type.elementOf(ts[1]))), cap);
            }
            case SIGN -> {
                if (!arity(c, 1)) return Type.ERROR;
                Type t = ck.value(args.get(0), Type.isNumeric(expected) ? expected : null);
                if (Type.isError(t)) return t;
                if (!Type.isNumeric(t)) return ck.error(Code.E0203, args.get(0).span(), "sign() needs a number, found " + t);
                return t;
            }
            case POW_MOD -> {
                if (!arity(c, 3)) return Type.ERROR;
                for (Arg a : args) ck.noMut(a);
                Type x = sameType(c, args, Type.isInt(expected) ? expected : null);
                if (Type.isError(x)) return x;
                if (!Type.isInt(x)) {
                    return ck.error(Code.E0201, c.span, "pow_mod() needs three integers of the same type, found " + joinArgTypes(args),
                        Type.isFloat(x) ? "for floats, use pow(x, n) and %" : null);
                }
                return x;
            }
            case MEAN, MEDIAN, VARIANCE, STDDEV -> {
                if (arity(c, 1)) statsArg(b, args.get(0));
                return Type.F64;
            }
            case RANDOM_U64, RANDOM_F64, RANDOM_INT -> {
                Type ret = b == Builtin.RANDOM_U64 ? Type.U64 : b == Builtin.RANDOM_F64 ? Type.F64 : Type.I64;
                if (!arity(c, b == Builtin.RANDOM_INT ? 3 : 1)) return ret;
                rngArg(c, args.get(0));
                for (int i = 1; i < args.size(); i++) i64Arg(b, args.get(i));
                return ret;
            }
            case SHUFFLE -> {
                if (!arity(c, 2)) return Type.VOID;
                sequenceArg(c, args.get(0));
                rngArg(c, args.get(1));
                return Type.VOID;
            }
            case BASE64_ENCODE, HEX_ENCODE, URL_ENCODE -> {
                boolean asText = ck.ctx.text == c;
                if (!arity(c, 1)) return Type.ERROR;
                if (b == Builtin.URL_ENCODE) textArg(b, args.get(0));
                else bytesArg(b, args.get(0));
                return formatted(c, b, expected, asText);
            }
            case BASE64_DECODE, HEX_DECODE, URL_DECODE -> {
                if (!arity(c, 1)) return Type.ERROR;
                Type t = textArg(b, args.get(0));
                // The bytes never outnumber the text, and a str of the text's capacity is what a caller stores them in.
                return t instanceof Type.Str ? optionOf(t) : Type.ERROR;
            }
            case SEAL -> {
                if (!arity(c, 1)) return Type.ERROR;
                Type want = Type.isSecret(expected) ? ((Type.StructT) expected).decl().fields.get(0).type : null;
                Type t = ck.value(args.get(0), want);
                if (Type.isError(t)) return Type.ERROR;
                if (t instanceof Type.Void || Checker.hasFunction(t)) {
                    return ck.error(Code.E0203, args.get(0).span(), "seal() needs a value, found " + t,
                        t instanceof Type.Void ? "this call returns nothing" : "a secret holds data, not functions");
                }
                if (want != null && !t.equals(want) && Type.assignable(t, want)) return expected;
                return secretOf(t);
            }
            case TRUST -> {
                if (!arity(c, 1)) return Type.ERROR;
                Type t = ck.value(args.get(0), expected);
                if (t instanceof Type.Void) {
                    return ck.error(Code.E0203, args.get(0).span(), "trust() needs a value, found " + t, "this call returns nothing");
                }
                return t;
            }
            case DECLASSIFY -> {
                if (!arity(c, 1)) return Type.ERROR;
                Type t = ck.value(args.get(0), null);
                if (!Type.isSecret(t)) {
                    if (!Type.isError(t)) {
                        ck.diags.error(Code.E0203, args.get(0).span(), "declassify() needs a Secret<T>, found " + t,
                            "a value that is not secret can be used as it is");
                    }
                    return Type.ERROR;
                }
                return ((Type.StructT) t).decl().fields.get(0).type;
            }
            case SECRET_EQ -> {
                if (!arity(c, 2)) return Type.BOOL;
                for (Arg a : args) secretTextArg(b, a, "a str or a Secret<str[N]>");
                return Type.BOOL;
            }
            case HMAC_SHA256 -> {
                Type ret = new Type.Str(64);
                if (!arity(c, 2)) return ret;
                secretTextArg(b, args.get(0), "a key: a str or a Secret<str[N]>");
                bytesArg(b, args.get(1));
                return ret;
            }
            case SHA256, CRC32 -> {
                Type ret = b == Builtin.SHA256 ? new Type.Str(64) : Type.U32;
                if (!arity(c, 1)) return ret;
                bytesArg(b, args.get(0));
                return ret;
            }
            case FORMAT_DATE, FORMAT_DATETIME -> {
                boolean zoned = b == Builtin.FORMAT_DATETIME && args.size() == 2;
                Type ret = new Type.Str(b == Builtin.FORMAT_DATE ? 10 : zoned ? 28 : 20);
                if (!zoned && !arity(c, 1)) return ret;
                i64Arg(b, args.get(0));
                if (zoned) zoneArg(b, args.get(1));
                return ret;
            }
            case UTC_OFFSET, FROM_LOCAL -> {
                Type ret = optionOf(Type.I64);
                if (!arity(c, 2)) return ret;
                i64Arg(b, args.get(0));
                zoneArg(b, args.get(1));
                return ret;
            }
            case NEXT_COMBINATION -> {
                if (!arity(c, 2)) return Type.BOOL;
                Arg idx = args.get(0);
                Type t = mutArg(idx, "next_combination() changes its first argument",
                    "write next_combination(mut " + ck.exprText(idx.expr()) + ", " + ck.exprText(args.get(1).expr()) + ")");
                if (!Type.isError(t) && !((t instanceof Type.ListT || t instanceof Type.ArrayT) && Type.I64.equals(Type.elementOf(t)))) {
                    ck.diags.error(Code.E0203, idx.span(), "next_combination() needs a list or array of i64 positions, found " + t,
                        "start from the first combination: var idx: [i64; 3] = [0, 1, 2];");
                }
                i64Arg(b, args.get(1));
                return Type.BOOL;
            }
            case WINDOWS, CHUNKS -> {
                if (!arity(c, 2)) return Type.ERROR;
                Type t = readArg(args.get(0));
                intArg(b, args.get(1), "the size");
                if (Type.isError(t)) return t;
                Type piece = t instanceof Type.ArrayT a ? new Type.ListT(a.elem(), a.len()) : t instanceof Type.ListT || t instanceof Type.Str ? t : null;
                if (piece == null) return ck.error(Code.E0203, args.get(0).span(), b.name + "() needs an array, list or str, found " + t);
                if (ck.ctx.pieces != c) {
                    return ck.error(Code.E0216, c.span, b.name + "() goes through its pieces in a for loop, and builds no list of them",
                        "write for w in " + ck.exprText(c) + " { }, and store what you need from each piece");
                }
                // The list type is nominal: the loop never builds it.
                return new Type.ListT(piece, 1);
            }
            case FREQUENCIES -> {
                if (!arity(c, 1)) return Type.ERROR;
                Type t = readArg(args.get(0));
                Type elem = t instanceof Type.ArrayT || t instanceof Type.ListT || t instanceof Type.Str ? Type.elementOf(t) : null;
                if (elem == null) {
                    if (!Type.isError(t)) ck.diags.error(Code.E0203, args.get(0).span(), "frequencies() needs an array, list or str, found " + t);
                    return Type.ERROR;
                }
                String example = "let c: map[" + (elem instanceof Type.Str ? "str[16]" : elem.toString()) + ", i64; 64] = " + ck.exprText(c) + ";";
                if (expected != null && Type.isError(expected)) return Type.ERROR;
                if (ck.ctx.stored != c || expected == null) {
                    return ck.error(Code.E0216, c.span, "frequencies() takes its type, and so its capacity, from the variable it is stored in",
                        "make the call the whole right-hand side of a typed let/var, an assignment or a return: " + example);
                }
                if (!(expected instanceof Type.MapT mt) || !mt.value().equals(Type.I64) || !Type.assignable(elem, mt.key())) {
                    return ck.error(Code.E0201, c.span, "frequencies() builds a map from the elements, " + elem + ", to i64, but " + expected
                        + " is expected", "store it in a variable of that type: " + example);
                }
                return expected;
            }
            case PREFIX_SUMS -> {
                if (!arity(c, 1)) return Type.ERROR;
                Arg a = args.get(0);
                Type t = readArg(a);
                if (Type.isError(t)) return t;
                Type elem = t instanceof Type.ArrayT || t instanceof Type.ListT ? Type.elementOf(t) : null;
                if (elem == null || !Type.isNumeric(elem)) {
                    return ck.error(Code.E0203, a.span(), "prefix_sums() needs an array or list of numbers, found " + t);
                }
                return t;
            }
            case FIRST, LAST -> {
                if (!arity(c, 1)) return Type.ERROR;
                Type t = readArg(args.get(0));
                if (Type.isError(t)) return t;
                Type elem = t instanceof Type.ArrayT || t instanceof Type.ListT || t instanceof Type.Str || t instanceof Type.DequeT
                    ? Type.elementOf(t) : null;
                if (elem == null) {
                    return ck.error(Code.E0203, args.get(0).span(), b.name + "() needs an array, list, str or deque, found " + t,
                        t instanceof Type.MapT || t instanceof Type.SetT ? "for the smallest or largest key, use " + b.name + "_key" : null);
                }
                return optionOf(elem);
            }
            case IS_ASCII -> {
                if (!arity(c, 1)) return Type.BOOL;
                Expr e = args.get(0).expr();
                Type t = ck.value(args.get(0), Checker.isUntyped(e) ? (codePointLiteral(e) ? Type.U32 : Type.U8) : null);
                Checker.readInPlace(e);
                if (!t.equals(Type.U8) && !t.equals(Type.U32) && !(t instanceof Type.Str) && !Type.isError(t)) {
                    ck.diags.error(Code.E0201, args.get(0).span(), "is_ascii() needs a u8 byte, a u32 code point or a str, found " + t,
                        Type.isInt(t) ? "convert it: is_ascii(u8(" + ck.exprText(e) + "))" : null);
                }
                return Type.BOOL;
            }
            case EQ_IGNORE_CASE -> {
                if (!arity(c, 2)) return Type.BOOL;
                textArg(b, args.get(0));
                textArg(b, args.get(1));
                return Type.BOOL;
            }
            case DIV_ROUND -> {
                if (!arity(c, 2)) return Type.ERROR;
                return ck.sameTwo(c, b, Type.isInt(expected) ? expected : null, Type::isInt, "integers",
                    "for floats, use round(a / b)");
            }
            case ALLOCATE -> {
                Type ret = new Type.ListT(Type.I64, 1);
                if (!arity(c, 2)) return Type.ERROR;
                i64Arg(b, args.get(0));
                Type t = readArg(args.get(1));
                if (Type.isError(t)) return Type.ERROR;
                if (!((t instanceof Type.ListT || t instanceof Type.ArrayT) && Type.I64.equals(Type.elementOf(t)))) {
                    return ck.error(Code.E0203, args.get(1).span(), "allocate() needs the weights as an array or list of i64, found " + t,
                        "for equal parts, give equal weights: allocate(total, [1, 1, 1])");
                }
                return new Type.ListT(Type.I64, t instanceof Type.ArrayT a ? a.len() : ((Type.ListT) t).cap());
            }
            case PERCENTILE -> {
                if (!arity(c, 2)) return Type.F64;
                statsArg(b, args.get(0));
                Type p = ck.value(args.get(1), Type.F64);
                if (!Type.isError(p) && !p.equals(Type.F64)) {
                    ck.diags.error(Code.E0201, args.get(1).span(), "percentile() needs the percentile as an f64 from 0.0 to 100.0, found " + p,
                        Type.isNumeric(p) ? "convert it: f64(" + ck.exprText(args.get(1).expr()) + ")" : null);
                }
                return Type.F64;
            }
            case MODE -> {
                if (!arity(c, 1)) return Type.ERROR;
                Arg a = args.get(0);
                Type t = readArg(a);
                if (Type.isError(t)) return t;
                Type elem = t instanceof Type.ArrayT || t instanceof Type.ListT ? Type.elementOf(t) : null;
                if (elem == null || !Type.isInt(elem)) {
                    return ck.error(Code.E0203, a.span(), "mode() needs an array or list of integers, found " + t,
                        "for other values, count them with frequencies(xs) and take the largest count");
                }
                return elem;
            }
            case PARSE_DECIMAL -> {
                Type ret = optionOf(Type.I64);
                if (!arity(c, 2)) return ret;
                textArg(b, args.get(0));
                intArg(b, args.get(1), "the number of decimals");
                return ret;
            }
            case FORMAT_DECIMAL -> {
                boolean asText = ck.ctx.text == c;
                if (!arity(c, 2)) return Type.ERROR;
                Type t = ck.value(args.get(0), Type.I64);
                if (!Type.isInt(t) && !Type.isError(t)) {
                    ck.diags.error(Code.E0201, args.get(0).span(), "format_decimal() needs an integer number of units, found " + t,
                        Type.isFloat(t) ? "for a float, use fixed(x, decimals)" : null);
                }
                intArg(b, args.get(1), "the number of decimals");
                return formatted(c, b, expected, asText);
            }
            case HTML_ESCAPE, CSV_FIELD -> {
                boolean asText = ck.ctx.text == c;
                if (b == Builtin.CSV_FIELD ? args.size() != 1 && !arity(c, 2) : !arity(c, 1)) return Type.ERROR;
                textArg(b, args.get(0));
                if (args.size() == 2) byteArg(b, args.get(1), "the separator");
                return formatted(c, b, expected, asText);
            }
            case URL_SCHEME, URL_HOST, URL_PATH, BASE64URL_DECODE, BASE32_DECODE -> {
                if (!arity(c, 1)) return Type.ERROR;
                Type t = textArg(b, args.get(0));
                return t instanceof Type.Str ? optionOf(t) : Type.ERROR;
            }
            case URL_PORT, PARSE_TIME, PARSE_DURATION -> {
                Type ret = optionOf(Type.I64);
                if (!arity(c, 1)) return ret;
                textArg(b, args.get(0));
                return ret;
            }
            case QUERY_GET, JSON_GET -> {
                if (!arity(c, 2)) return Type.ERROR;
                Type t = textArg(b, args.get(0));
                textArg(b, args.get(1));
                return t instanceof Type.Str ? optionOf(t) : Type.ERROR;
            }
            case TRUNCATE -> {
                if (args.size() != 2 && !arity(c, 3)) return Type.ERROR;
                Type t = textArg(b, args.get(0));
                intArg(b, args.get(1), "the most bytes");
                if (args.size() == 3) textArg(b, args.get(2));
                return t;
            }
            case BASE64URL_ENCODE, BASE32_ENCODE -> {
                boolean asText = ck.ctx.text == c;
                if (!arity(c, 1)) return Type.ERROR;
                bytesArg(b, args.get(0));
                return formatted(c, b, expected, asText);
            }
            case DAY_OF_YEAR -> {
                if (!arity(c, 1)) return Type.I64;
                i64Arg(b, args.get(0));
                return Type.I64;
            }
            case ISO_WEEK -> {
                Type ret = new Type.TupleT(List.of(Type.I64, Type.I64));
                if (!arity(c, 1)) return ret;
                i64Arg(b, args.get(0));
                return ret;
            }
            case SHA1, SHA512 -> {
                Type ret = new Type.Str(b == Builtin.SHA1 ? 40 : 128);
                if (!arity(c, 1)) return ret;
                bytesArg(b, args.get(0));
                return ret;
            }
            case HMAC_SHA1, HMAC_SHA512 -> {
                Type ret = new Type.Str(b == Builtin.HMAC_SHA1 ? 40 : 128);
                if (!arity(c, 2)) return ret;
                secretTextArg(b, args.get(0), "a key: a str or a Secret<str[N]>");
                bytesArg(b, args.get(1));
                return ret;
            }
            case TOTP -> {
                Type ret = new Type.Str(6);
                if (!arity(c, 2)) return ret;
                secretTextArg(b, args.get(0), "the key as Base32 text: a str or a Secret<str[N]>");
                i64Arg(b, args.get(1));
                return ret;
            }
            case IS_IP, IS_PUBLIC_IP, IS_UUID -> {
                if (!arity(c, 1)) return Type.BOOL;
                textArg(b, args.get(0));
                return Type.BOOL;
            }
            case CIDR_CONTAINS, GLOB_MATCH -> {
                if (!arity(c, 2)) return Type.BOOL;
                textArg(b, args.get(b == Builtin.CIDR_CONTAINS ? 1 : 0));
                Arg p = args.get(b == Builtin.CIDR_CONTAINS ? 0 : 1);
                textArg(b, p);
                if (p.expr() instanceof StrLit lit) {
                    String why = b == Builtin.CIDR_CONTAINS ? (alang.interp.Toolkit.parseCidr(lit.value, lit.value.length) == null
                        ? "it is not an IPv4 address with /0 to /32 or an IPv6 address with /0 to /128" : null)
                        : alang.interp.Toolkit.globProblem(lit.value, lit.value.length);
                    if (why != null) {
                        ck.diags.error(Code.E0202, lit.span, "this " + (b == Builtin.CIDR_CONTAINS ? "network" : "glob pattern")
                            + " is not valid: " + why, b == Builtin.CIDR_CONTAINS ? "write it as 10.0.0.0/8 or fd00::/8"
                            : "special characters are ? * [ ] and \\; put a \\ before one to match it");
                    }
                }
                return Type.BOOL;
            }
            case EDIT_DISTANCE -> {
                if (!arity(c, 2)) return Type.I64;
                textArg(b, args.get(0));
                textArg(b, args.get(1));
                return Type.I64;
            }
            case UUID_V5 -> {
                Type ret = new Type.Str(36);
                if (!arity(c, 2)) return ret;
                textArg(b, args.get(0));
                if (args.get(0).expr() instanceof StrLit lit && !alang.interp.Toolkit.isUuid(lit.value, lit.value.length)) {
                    ck.diags.error(Code.E0202, lit.span, "the namespace of uuid_v5() is not a UUID",
                        "write it as 8-4-4-4-12 hexadecimal digits, such as 6ba7b810-9dad-11d1-80b4-00c04fd430c8 for DNS names");
                }
                bytesArg(b, args.get(1));
                return ret;
            }
            case JSON_LEN -> {
                Type ret = optionOf(Type.I64);
                if (!arity(c, 2)) return ret;
                textArg(b, args.get(0));
                textArg(b, args.get(1));
                return ret;
            }
            case JSON_KEYS -> {
                if (!arity(c, 2)) return Type.ERROR;
                textArg(b, args.get(0));
                textArg(b, args.get(1));
                Type want = ck.successType(expected);
                if (ck.fallible(expected) != 1 || !(want instanceof Type.ListT lt && lt.elem() instanceof Type.Str st)
                    || lt.cap() < 0 || st.cap() < 0) {
                    return ck.error(Code.E0201, c.span, "json_keys() takes its type from the Option<list[str[K]; M]> it is stored in",
                        "store it in a variable of that type: let ks: Option<list[str[32]; 16]> = " + ck.exprText(c) + ";");
                }
                return expected;
            }
            case QUERY_SET -> {
                boolean asText = ck.ctx.text == c;
                if (!arity(c, 3)) return Type.ERROR;
                for (Arg a : args) textArg(b, a);
                return formatted(c, b, expected, asText);
            }
            case URL_JOIN -> {
                if (!arity(c, 2)) return Type.ERROR;
                Type x = textArg(b, args.get(0));
                Type y = textArg(b, args.get(1));
                if (!(x instanceof Type.Str s1) || !(y instanceof Type.Str s2)) return Type.ERROR;
                if (s1.cap() < 0 || s2.cap() < 0) {
                    return ck.error(Code.E0203, c.span, "url_join() makes a str of the capacity of its two arguments together and one more, "
                        + "and one is a " + (s1.cap() < 0 ? s1 : s2) + " of any capacity", "narrow it first: str[256](s)");
                }
                return optionOf(new Type.Str((int) Math.min(Integer.MAX_VALUE, (long) s1.cap() + s2.cap() + 1)));
            }
            case FORMAT_DURATION -> {
                boolean asText = ck.ctx.text == c;
                if (!arity(c, 1)) return Type.ERROR;
                i64Arg(b, args.get(0));
                return formatted(c, b, expected, asText);
            }
            case FORMAT_TIME -> {
                Type ret = new Type.Str(8);
                if (!arity(c, 1)) return ret;
                i64Arg(b, args.get(0));
                return ret;
            }
            case TRY_CONVERT -> {
                if (!arity(c, 1)) return Type.ERROR;
                Arg a = args.get(0);
                Type x = readArg(a);
                Type want = ck.successType(expected);
                if (ck.fallible(expected) != 1 || want == null) {
                    return ck.error(Code.E0201, c.span, "try_convert() takes its type from the Option<T> it is stored in",
                        "store it in a variable of that type: let b: Option<u8> = " + ck.exprText(c) + ";");
                }
                if (Type.isError(x) || Type.isError(want)) return Type.ERROR;
                boolean ok = Type.isInt(want) && !Type.kind(want).wide()
                    ? (Type.isNumeric(x) && !Type.kind(x).wide()) || x instanceof Type.Str
                    : want instanceof Type.Str ws ? x instanceof Type.Str && ws.cap() >= 0
                    : want instanceof Type.ListT wl && wl.cap() >= 0 && x instanceof Type.ListT xl && xl.elem().equals(wl.elem());
                if (!ok) {
                    return ck.error(Code.E0201, c.span, "try_convert() has no conversion from " + x + " to " + want,
                        Type.isFloat(want) ? "f64(x) converts a number without failing, and parse_f64(s) reads text"
                            : "it converts to an integer type (i8 to i64, u8 to u64) from a number or a str, to a str[N] from a "
                            + "str, and to a list[T; N] from a list of the same T");
                }
                return expected;
            }
            case SWAP_BYTES -> {
                if (!arity(c, 1)) return Type.ERROR;
                Type t = ck.value(args.get(0), Type.isInt(expected) ? expected : null);
                if (Type.isError(t)) return t;
                if (!Type.isInt(t) || Type.kind(t).wide()) {
                    return ck.error(Code.E0203, args.get(0).span(), "swap_bytes() needs an integer of 8 to 64 bits, found " + t);
                }
                return t;
            }
            case READ_LE, READ_BE -> {
                if (!arity(c, 2)) return Type.ERROR;
                bytesArg(b, args.get(0));
                indexArg(b, args.get(1));
                if (expected != null && Type.isError(expected)) return Type.ERROR;
                if (!Type.isInt(expected) || Type.kind(expected).wide()) {
                    return ck.error(Code.E0201, c.span, b.name + "() takes its integer type, and so how many bytes it reads, from "
                        + "where it is used" + (expected == null ? "" : ", and " + expected + " is no integer of 8 to 64 bits"),
                        "store it in a typed variable: let n: u32 = " + ck.exprText(c) + ";");
                }
                return expected;
            }
            case PUSH_LE, PUSH_BE -> {
                if (!arity(c, 2)) return Type.VOID;
                Arg target = args.get(0);
                Type t = mutArg(target, b.name + "() modifies its first argument", "write " + b.name + "(mut " + ck.exprText(target.expr())
                    + ", " + ck.exprText(args.get(1).expr()) + ")");
                if (!Type.isError(t) && !(t instanceof Type.Str) && !(t instanceof Type.ListT l && l.elem().equals(Type.U8))) {
                    ck.diags.error(Code.E0203, target.span(), b.name + "() needs a list of u8 or a str, found " + t);
                }
                Arg v = args.get(1);
                ck.noMut(v);
                if (Checker.isUntyped(v.expr())) {
                    ck.expr(v.expr(), null);
                    ck.diags.error(Code.E0201, v.span(), b.name + "() writes as many bytes as the type of the value has, and "
                        + ck.exprText(v.expr()) + " has none of its own", "give it one: " + b.name + "(mut " + ck.exprText(target.expr())
                        + ", u32(" + ck.exprText(v.expr()) + "))");
                    return Type.VOID;
                }
                Type x = ck.expr(v.expr(), null);
                if (!Type.isError(x) && (!Type.isInt(x) || Type.kind(x).wide())) {
                    ck.diags.error(Code.E0203, v.span(), b.name + "() needs an integer of 8 to 64 bits, found " + x);
                }
                return Type.VOID;
            }
            case PANIC -> {
                if (!arity(c, 1)) return Type.VOID;
                // The message is written out, as print writes it: f"bad {x}" and fixed(x, 2) need no str of their own.
                ck.noMut(args.get(0));
                Expr outer = ck.ctx.text;
                ck.ctx.text = args.get(0).expr();
                Type t = ck.expr(args.get(0).expr(), null);
                ck.ctx.text = outer;
                if (!(t instanceof Type.Str) && !Type.isError(t)) {
                    ck.diags.error(Code.E0201, args.get(0).span(), "panic() needs a string message, found " + t);
                }
                return Type.VOID;
            }
        }
        throw new IllegalStateException();
    }

    /**
     * The second argument of contains, index_of, last_index_of or count (b), whose first, of type t, is a str, array or
     * list: a pattern in a str ({@code pattern} names it), or an element.
     */
    private void needleArg(Builtin b, Type t, List<Arg> args, String pattern, String what) {
        if (t instanceof Type.Str) {
            textPattern(b, args.get(1), pattern);
        } else if (t instanceof Type.ArrayT || t instanceof Type.ListT) {
            ck.noMut(args.get(1));
            Type elem = Type.elementOf(t);
            Type x = ck.expr(args.get(1).expr(), elem);
            if (!Type.comparable(x, elem)) {
                ck.diags.error(Code.E0201, args.get(1).span(), b.name + "() " + what + " of type " + elem + ", found " + x);
            }
        } else {
            ck.expr(args.get(1).expr(), null);
            if (!Type.isError(t)) ck.diags.error(Code.E0203, args.get(0).span(), b.name + "() needs a str, array or list, found " + t);
        }
    }

    /** A character literal beyond ASCII, 'é' or '\\u{20AC}': a code point, which a u8 cannot hold. */
    private static boolean codePointLiteral(Expr e) {
        return e instanceof IntLit lit && lit.codePoint;
    }

    private void printable(Arg a) {
        ck.noMut(a);
        warnCharLiteral(a);
        Expr outer = ck.ctx.text;
        ck.ctx.text = a.expr();
        Type t = ck.expr(a.expr(), null);
        ck.ctx.text = outer;
        if (t instanceof Type.Str) Checker.readInPlace(a.expr());
        if (t instanceof Type.Void) ck.diags.error(Code.E0201, a.span(), "cannot print a call that returns nothing");
    }

    private void warnCharLiteral(Arg a) {
        if (a.expr() instanceof IntLit lit && lit.isChar) {
            ck.diags.warning(Code.W0303, a.span(), "character literal " + ck.exprText(a.expr()) + " is the number " + lit.value
                + " and prints as digits", "to add the character to a str use push(mut s, " + ck.exprText(a.expr()) + ")");
        }
    }

    /** The number of groups that capture in a literal pattern of re_captures, or -1 if it is not valid (reported already). */
    private static int groupsOf(StrLit lit) {
        try {
            return alang.interp.Regex.compile(lit.value, lit.value.length, true).groups;
        } catch (alang.interp.Regex.BadPattern e) {
            return -1;
        }
    }

    /** The hint for a pattern that is not valid, by why. */
    private static String regexHint(String why) {
        if (why.startsWith("more than " + alang.interp.Regex.MAX_GROUPS + " groups") || why.contains("inside a lookaround cannot")) {
            return "write a group that only groups as (?:...), which captures nothing";
        }
        if (why.contains("lookaround")) {
            return "a lookaround only asks whether its pattern matches there: give it no groups that capture, backreferences "
                + "or lookarounds of its own";
        }
        if (why.contains("backreference") || why.contains("group name") || why.contains("same name")) {
            return "groups are numbered by their ( from 1, and \\1 to \\9 refer to them; name one (?<name>...), a letter or _ "
                + "then letters, digits and _, and refer to it as \\k<name>";
        }
        if (why.startsWith("unknown kind of group")) {
            return "there are no flags such as (?i): write [Aa] for a letter in either case";
        }
        return "special characters are . [ ] ( ) | * + ? { } ^ $ and \\; put a \\ before one to match it, and "
            + "write the pattern as a raw string, r\"...\", so that each \\ reaches it as it is";
    }

    /** An integer argument, such as a width or a number of decimals. */
    /** A regular expression: a str, compiled now when it is written out, so that a mistake in it is an error, not a trap. */
    private Type regexArg(Builtin b, Arg a) {
        Type t = textArg(b, a);
        if (a.expr() instanceof StrLit lit) {
            try {
                alang.interp.Regex.compile(lit.value, lit.value.length, b == Builtin.RE_CAPTURES);
            } catch (alang.interp.Regex.BadPattern e) {
                ck.diags.error(Code.E0202, lit.span, "this pattern is not a valid regular expression: " + e.getMessage()
                    + " at byte " + e.at, regexHint(e.getMessage()));
            }
        }
        return t;
    }

    /** A single u8 byte, such as a character literal. */
    private void byteArg(Builtin b, Arg a, String what) {
        Type t = ck.value(a, Type.U8);
        Checker.readInPlace(a.expr());
        if (!Type.isError(t) && !t.equals(Type.U8)) {
            ck.diags.error(Code.E0201, a.span(), b.name + "() needs a u8 byte for " + what + ", found " + t,
                t instanceof Type.Str ? "write the character in single quotes: ';'" : null);
        }
    }

    /** A text of secret_eq, or the key of hmac_sha256: a str, read in place, or a Secret<str[N]>. */
    private void secretTextArg(Builtin b, Arg a, String need) {
        Type t = ck.value(a, null);
        if (t instanceof Type.Str) {
            Checker.readInPlace(a.expr());
            return;
        }
        if (Type.isSecret(t) && ((Type.StructT) t).decl().fields.get(0).type instanceof Type.Str) return;
        if (!Type.isError(t)) ck.diags.error(Code.E0203, a.span(), b.name + "() needs " + need + ", found " + t);
    }

    /** The data of hash, sha256, crc32 and the encoders: a str, or an array or list of u8, read in place. */
    private void bytesArg(Builtin b, Arg a) {
        Type t = readArg(a);
        boolean bytes = t instanceof Type.Str
            || (t instanceof Type.ListT || t instanceof Type.ArrayT) && Type.U8.equals(Type.elementOf(t));
        if (!bytes && !Type.isError(t)) {
            ck.diags.error(Code.E0203, a.span(), b.name + "() needs a str or an array or list of u8, found " + t,
                Type.isInt(t) ? (b == Builtin.HASH ? "hash" : "use") + " its text: var s: str[24] = \"\"; append(mut s, " + ck.exprText(a.expr()) + "); then "
                    + b.name + "(s)" : null);
        }
    }

    /** The generator of random_u64, random_int, random_f64 and shuffle: a `mut` u64 or i64 variable, its state. */
    private void rngArg(Call c, Arg a) {
        Type t;
        if (!a.mut()) {
            t = ck.expr(a.expr(), null);
            ck.missingMut(a, c.name + "() advances the generator, so its state is passed as `mut`",
                "write " + c.name + "(" + (c.builtin == Builtin.SHUFFLE ? "mut xs, " : "") + "mut " + ck.exprText(a.expr())
                    + (c.builtin == Builtin.RANDOM_INT ? ", lo, hi" : "") + ")");
        } else {
            t = ck.mutPlace(a.expr());
        }
        if (!Type.isError(t) && !t.equals(Type.U64) && !t.equals(Type.I64)) {
            ck.diags.error(Code.E0201, a.span(), c.name + "() needs the generator's state, a u64 or i64 variable, found " + t,
                "declare one with a seed: var rng: u64 = 42;");
        }
    }

    /** An i64, as the date functions take: a narrower integer is converted with i64(x), as elsewhere. */
    /** The name of an IANA time zone: a str, checked now when it is written out. */
    private void zoneArg(Builtin b, Arg a) {
        textArg(b, a);
        if (a.expr() instanceof StrLit lit && alang.interp.TimeZones.find(lit.value, lit.value.length) < 0) {
            String name = new String(lit.value, java.nio.charset.StandardCharsets.UTF_8);
            String last = name.substring(name.lastIndexOf('/') + 1).replace(' ', '_');
            List<String> like = new ArrayList<>();
            for (String z : alang.interp.TimeZones.names()) {
                if (z.equalsIgnoreCase(name) || z.substring(z.lastIndexOf('/') + 1).equalsIgnoreCase(last)) like.add(z);
            }
            ck.diags.error(Code.E0202, lit.span, b.name + "() has no time zone named " + ck.exprText(lit),
                like.isEmpty() ? "zones have IANA names, Area/City, such as \"Europe/Warsaw\", \"America/New_York\" or \"UTC\""
                    : "did you mean " + String.join(" or ", like.stream().map(z -> "\"" + z + "\"").toList()) + "?");
        }
    }

    private void i64Arg(Builtin b, Arg a) {
        Type t = ck.value(a, Type.I64);
        if (!Type.isError(t) && !t.equals(Type.I64)) {
            ck.diags.error(Code.E0201, a.span(), b.name + "() needs an i64, found " + t,
                Type.isInt(t) ? "convert it: i64(" + ck.exprText(a.expr()) + ")" : null);
        }
    }

    private void intArg(Builtin b, Arg a, String what) {
        Type t = ck.value(a, Type.I64);
        if (!Type.isInt(t) && !Type.isError(t)) {
            ck.diags.error(Code.E0201, a.span(), b.name + "() needs an integer for " + what + ", found " + t);
        }
    }

    /**
     * The type of fixed, pad_left and pad_right: written out by print or append, or padded, they build no str
     * and have a nominal str[0]; otherwise they take the type of the variable they are stored in.
     */
    private Type formatted(Call c, Builtin b, Type expected, boolean asText) {
        if (asText) {
            c.asText = true;
            return new Type.Str(0);
        }
        return storedType(c, b, expected);
    }

    /** Secret<t>: the instance of the built-in Secret for t. */
    private Type secretOf(Type t) {
        Item made = ck.instantiate(ck.structs.get("Secret"), List.of(t));
        return made == null ? Type.ERROR : Checker.typeOf(made);
    }

    /**
     * The builtins that may take a value holding a secret: those that only store, move, count or pass it on, or that use a
     * secret by design without revealing it. heap_push and heap_pop order the values, so only with a `before` of the
     * program's (which cannot look into a secret either).
     */
    static boolean takesSecrets(Builtin b, int args) {
        return switch (b) {
            case LEN, CAP, PUSH, PUSH_FRONT, POP, CLEAR, UNWRAP_OR, OK_OR, OK, IS_SOME, IS_NONE, IS_OK, IS_ERR, INSERT, REMOVE, POP_FRONT, SWAP, EXTEND,
                 FILL, ROTATE, REVERSE, FIRST, LAST, ZIP, GET, GET_OR, KEYS, VALUES, SLICE, SHUFFLE, TRANSFORM, FOLD, ANY, ALL,
                 COUNT_IF, FIND_INDEX, RETAIN, MIN_BY, MAX_BY, SORT_BY, SORT_BY_KEY, WINDOWS, CHUNKS, FIRST_KEY, LAST_KEY,
                 FLOOR_KEY, CEIL_KEY, SEAL, DECLASSIFY, SECRET_EQ, HMAC_SHA256, HMAC_SHA1, HMAC_SHA512, TOTP, TRUST -> true;
            case HEAP_PUSH -> args == 3;
            case HEAP_POP -> args == 2;
            default -> false;
        };
    }

    /** Result<t, e>: the instance of the built-in Result for t and e. */
    private Type resultOf(Type t, Type e) {
        Item made = ck.instantiate(ck.enums.get("Result"), List.of(t, e));
        return made == null ? Type.ERROR : Checker.typeOf(made);
    }

    /** Option<t>: the instance of the built-in Option for t. */
    private Type optionOf(Type t) {
        Item made = ck.instantiate(ck.enums.get("Option"), List.of(t));
        return made == null ? Type.ERROR : Checker.typeOf(made);
    }

    /**
     * The function argument of any, all, count_if, find_index, retain and sort_by: a function of type {@code want},
     * passed by name, which the call then calls.
     */
    private void fnArg(Call c, Arg a, Type.FnT want) {
        // No type parameters to fix: the function must have exactly this type, type variables of the caller included.
        FnDecl f = ck.functionValue(a, want, null, new HashMap<>(), null);
        if (f == null) return;
        if (f == Checker.DYNAMIC) {
            // A variable that holds a function value: the builtin calls whichever function it holds, as often as it
            // calls one, so it must be a variable, which reading again gives the same.
            if (a.expr() instanceof Name n && n.local != null) {
                c.fnArgLocal = n.local;
            } else {
                ck.diags.error(Code.E0201, a.span(), c.name + "() takes a function by its name, or a variable that holds one",
                    "store it in a variable first: let f: " + want + " = " + ck.exprText(a.expr()) + ";");
            }
            return;
        }
        c.fnArg = f;
        if (ck.ctx.routine != null) {
            ck.ctx.routine.fnValues.add(f);
            ck.ctx.routine.callees.add(f);
        }
    }

    /**
     * The declared result type of the function an argument names (f, a parameter of a function type, or ns.f),
     * without reporting anything: what transform builds a list of. Null when it names no function with one type,
     * which {@link #fnArg} then reports.
     */
    private Type resultOfFnArg(Arg a) {
        if (a.mut()) return null;
        if (a.expr() instanceof Lambda l) {
            Type.FnT t = ck.closures.check(l);
            return t == null ? null : t.ret();
        }
        if (a.expr() instanceof Name n) {
            LocalVar lv = ck.lookupLocal(n.name);
            if (lv != null) return lv.type instanceof Type.FnT ft ? ft.ret() : null;
            FnDecl d = ck.fns.get(n.name);
            if (d == null || d.generic()) return null;
            ck.functions.signature(d);
            return d.ret;
        }
        if (a.expr() instanceof FieldAccess fa && fa.target instanceof Name q && ck.lookupLocal(q.name) == null
            && ck.aliasScope(q.name) != null) {
            FnDecl d = ck.fns.in(ck.aliasScope(q.name), fa.name);
            if (d == null || d.generic()) return null;
            int saved = ck.ctx.scope;
            ck.ctx.scope = d.scope;
            ck.functions.signature(d);
            ck.ctx.scope = saved;
            return d.ret;
        }
        return null;
    }

    /**
     * variants(E): replaces the argument, the name of the enum E, with E.A, E.B, ... (once: a function checked again
     * keeps them), and types them as an array.
     */
    private Type variantsOf(Call c) {
        if (c.variantsOf == null) {
            if (!arity(c, 1)) return Type.ERROR;
            Arg a = c.args.get(0);
            EnumDecl d = null;
            String qual = null;
            if (a.expr() instanceof Name n && ck.lookupLocal(n.name) == null && !ck.consts.containsKey(n.name)) {
                d = ck.enums.get(n.name);
            } else if (a.expr() instanceof FieldAccess f && f.target instanceof Name q && ck.lookupLocal(q.name) == null
                && !ck.consts.containsKey(q.name) && ck.aliasScope(q.name) != null) {
                d = ck.enums.in(ck.aliasScope(q.name), f.name);
                qual = q.name;
            }
            if (d == null) {
                Type t = a.mut() ? Type.ERROR : ck.expr(a.expr(), null);
                if (!Type.isError(t) || a.mut()) {
                    ck.diags.error(Code.E0203, a.span(), "variants() needs the name of an enum, as in variants(Color)"
                        + (Type.isError(t) ? "" : ", found a value of type " + t));
                }
                return Type.ERROR;
            }
            if (!d.generics.params.isEmpty()) {
                return ck.error(Code.E0203, a.span(), "variants() needs an enum without type parameters, found `" + d.name + "`");
            }
            for (Variant v : d.variants) {
                if (!v.payloadRefs.isEmpty()) {
                    return ck.error(Code.E0203, a.span(), "variants() needs an enum whose variants carry no values, but `"
                        + d.name + "." + v.name + "` carries " + v.payloadRefs.size(),
                        "list them yourself: [" + d.name + "." + v.name + "(...), ...]");
                }
            }
            Span sp = a.span();
            c.args.clear();
            for (Variant v : d.variants) {
                Expr target = qual == null ? new Name(sp, d.name) : new FieldAccess(sp, new Name(sp, qual), d.name, sp);
                c.args.add(new Arg(sp, false, new FieldAccess(sp, target, v.name, sp)));
            }
            c.variantsOf = d;
        }
        Type elem = Type.ERROR;
        for (Arg a : c.args) elem = ck.expr(a.expr(), null);
        if (Type.isError(elem)) return Type.ERROR;
        return new Type.ArrayT(elem, c.args.size());
    }

    private boolean arity(Call c, int n) {
        if (c.args.size() == n) return true;
        Builtin b = c.builtin;
        ck.diags.error(Code.E0204, c.span, b.name + "() takes " + n + " argument(s) but " + c.args.size() + " were given",
            "signature: " + b.signature);
        for (Arg a : c.args) ck.expr(a.expr(), null);
        return false;
    }

    /** v, a value stored as an element of t (a list, array or str) unless t is an error. */
    private void elementArg(Arg v, Type t) {
        ck.noMut(v);
        Type elem = Type.isError(t) ? null : Type.elementOf(t);
        Type vt = ck.expr(v.expr(), elem);
        if (elem != null) ck.requireAssignable(v.expr(), vt, elem);
    }

    /** The type of an argument a builtin modifies: a `mut` place, or else E0207 with the message and hint. */
    private Type mutArg(Arg a, String message, String hint) {
        if (a.mut()) return ck.mutPlace(a.expr());
        Type t = ck.expr(a.expr(), null);
        ck.missingMut(a, message, hint);
        return t;
    }

    /** The str that append or push_char (b) adds to: a `mut` str place, the rest of whose example call is {@code rest}. */
    private void strTarget(Builtin b, Arg target, String rest) {
        Type t = mutArg(target, b.name + "() modifies its first argument", "write " + b.name + "(mut " + ck.exprText(target.expr()) + rest);
        if (target.mut() && !(t instanceof Type.Str) && !Type.isError(t)) {
            ck.diags.error(Code.E0203, target.span(), b.name + "() needs a str[N] target, found " + t,
                t instanceof Type.ListT ? "use push(mut xs, value) for lists" : null);
        }
    }

    /** Checks an argument read in place, such as the collection a search goes through. */
    private Type readArg(Arg a) {
        Type t = ck.value(a, null);
        Checker.readInPlace(a.expr());
        return t;
    }

    /**
     * Checks operands that share a type, the way {@link Checker#sameTypeOperands} checks two: the first that is not
     * a bare literal (or, among literals, the first float literal) gives the type, else {@code hint}.
     * Returns the type, or ERROR after reporting operands of different types.
     */
    private Type sameType(Call c, List<Arg> args, Type hint) {
        int anchor = 0;
        for (int i = 0; i < args.size(); i++) {
            Expr e = args.get(i).expr();
            if (!Checker.isUntyped(e)) {
                anchor = i;
                break;
            }
            if (hint == null && Checker.hasFloatLiteral(e) && !Checker.hasFloatLiteral(args.get(anchor).expr())) anchor = i;
        }
        Type t = ck.expr(args.get(anchor).expr(), hint);
        Type[] ts = new Type[args.size()];
        ts[anchor] = t;
        for (int i = 0; i < args.size(); i++) if (i != anchor) ts[i] = ck.expr(args.get(i).expr(), Type.isError(t) ? hint : t);
        for (Type x : ts) if (Type.isError(x)) return Type.ERROR;
        for (Type x : ts) {
            if (!x.equals(t)) {
                return ck.error(Code.E0201, c.span, c.name + "() needs operands of the same type, found " + joinArgTypes(args),
                    "convert them to one type, e.g. " + t + "(...)");
            }
        }
        return t;
    }

    private static String joinArgTypes(List<Arg> args) {
        return String.join(", ", args.stream().map(a -> String.valueOf(a.expr().type)).toList());
    }

    /** A read-only str argument; returns its type, or ERROR after reporting another type. */
    private Type textArg(Builtin b, Arg a) {
        Type t = readArg(a);
        if (Type.isError(t) || t instanceof Type.Str) return t;
        return ck.error(Code.E0203, a.span(), b.name + "() needs a str, found " + t);
    }

    /** What a text function looks for, splits on or puts in: a str or a single u8 byte (a character literal). */
    private void textPattern(Builtin b, Arg a, String what) {
        Type t = ck.value(a, Checker.isUntyped(a.expr()) ? Type.U8 : null);
        Checker.readInPlace(a.expr());
        if (!Type.isError(t) && !(t instanceof Type.Str) && !t.equals(Type.U8)) {
            ck.diags.error(Code.E0201, a.span(), b.name + "() needs a str or a u8 byte for " + what + ", found " + t,
                Type.isInt(t) ? "convert it: u8(" + ck.exprText(a.expr()) + ")" : null);
        }
    }

    /** A position: an integer of any type, like an index. */
    private void indexArg(Builtin b, Arg a) {
        Type t = ck.value(a, Type.I64);
        if (!Type.isInt(t) && !Type.isError(t)) ck.diags.error(Code.E0212, a.span(), b.name + "() needs an integer position, found " + t);
    }

    /**
     * The type of split, words, join and replace: that of the variable they initialize or are assigned to,
     * or of the function's return value, since the capacity of what they build cannot be computed.
     */
    private Type storedType(Call c, Builtin b, Type expected) {
        boolean list = b == Builtin.SPLIT || b == Builtin.WORDS || b == Builtin.CHARS || b == Builtin.RE_SPLIT || b == Builtin.SPLIT_CSV;
        boolean loops = b == Builtin.SPLIT || b == Builtin.WORDS;
        String example = switch (b) {
            case SPLIT, RE_SPLIT -> "let parts: list[str[32]; 16] = ";
            case SPLIT_CSV -> "let fields: list[str[32]; 16] = ";
            case WORDS -> "let ws: list[str[32]; 16] = ";
            case CHARS -> "let cs: list[u32; 64] = ";
            case JOIN -> "let line: str[256] = ";
            case FIXED, PAD_LEFT, PAD_RIGHT, PAD_CENTER, TO_BASE, REPEAT, VARIANT_NAME, GROUP_DIGITS, FORMAT_DECIMAL -> "let text: str[32] = ";
            case TO_JSON -> "let json: str[256] = ";
            case CONCAT -> "let text: str[64] = ";
            default -> "let text: str[256] = ";
        } + ck.exprText(c) + ";";
        if (c.fstring && (ck.ctx.stored != c || expected == null)) {
            return ck.error(Code.E0216, c.span, "an f-string makes text: write it out, or store it in a typed str",
                "pass it to print, append or panic, as in print(" + ck.exprText(c) + "), or make it the whole right-hand side "
                    + "of a typed let/var, an assignment or a return, and pass on the variable: " + example);
        }
        if (b.formats() && (ck.ctx.stored != c || expected == null)) {
            return ck.error(Code.E0216, c.span, b.name + "() makes text: write it out, or store it in a typed str",
                "pass it to print or append, as in append(mut s, " + ck.exprText(c) + "), or make it the whole right-hand "
                    + "side of a typed let/var, an assignment or a return: " + example);
        }
        if (expected != null && Type.isError(expected)) return Type.ERROR;
        if (ck.ctx.stored != c || expected == null) {
            return ck.error(Code.E0216, c.span, b.name + "() takes its type, and so its capacity, from the variable it is stored in",
                "make the call the whole right-hand side of a typed let/var, an assignment or a return: " + example
                    + (b == Builtin.CHARS ? " or, to go through the code points one at a time without a list: for c in " + ck.exprText(c) + " { }"
                    : loops ? " or, to go through the pieces one at a time without a list: for p in " + ck.exprText(c) + " { }" : ""));
        }
        boolean ok = b == Builtin.CHARS ? expected instanceof Type.ListT l && l.elem().equals(Type.U32)
            : list ? expected instanceof Type.ListT l && l.elem() instanceof Type.Str : expected instanceof Type.Str;
        if (!ok && c.fstring) {
            return ck.error(Code.E0201, c.span, "an f-string makes a str[N], but " + expected + " is expected",
                "store it in a str: " + example);
        }
        if (!ok) {
            return ck.error(Code.E0201, c.span, b.name + "() builds a " + (b == Builtin.CHARS ? "list[u32; M]" : list ? "list[str[K]; M]" : "str[N]")
                + ", but " + expected + " is expected", "store it in a variable of that type: " + example);
        }
        return expected;
    }

    /**
     * W0307: split or words of text that is not a constant, stored in a list its pieces may not fit. A str[K]
     * splits into up to K / L + 1 pieces on a separator of L bytes (L is 1 unless it is a literal), and into up
     * to (K + 1) / 2 words, each of up to K bytes. Test blocks run on the text they choose, and are left alone.
     */
    private void warnSplitFit(Call c, Builtin b, Type.Str text, Type.ListT list, Type.Str piece) {
        Expr source = c.args.get(0).expr();
        if (Checker.isConst(source) || ck.ctx.routine instanceof TestDecl) return;
        boolean words = b == Builtin.WORDS;
        long k = text.cap();
        String from;
        if (k < 0) {
            from = "from a " + text + " of any length it can make any number of pieces of any length";
        } else {
            long sep = !words && c.args.get(1).expr() instanceof StrLit lit ? Math.max(1, lit.value.length) : 1;
            long pieces = words ? (k + 1) / 2 : k / sep + 1;
            if (pieces <= list.cap() && k <= piece.cap()) return;
            from = "from a " + text + " it can make up to " + pieces + (words ? " words" : " pieces") + " of up to " + k + " bytes";
        }
        String target = words ? "ws" : "parts";
        String rest = c.args.size() > 1 ? ", " + ck.exprText(c.args.get(1).expr()) : "";
        ck.diags.warning(Code.W0307, c.span, b.name + "() may not fit " + list + ": " + from + ", and one that does not fit "
                + "traps (R0004)",
            "to handle any text, use try_" + b.name + ", which returns false instead of trapping: var " + target + ": " + list
                + " = []; let ok: bool = try_" + b.name + "(mut " + target + ", " + ck.exprText(source) + rest
                + "); or go through the pieces one at a time: for p in " + ck.exprText(c) + " { }");
    }

    /** The numbers of mean, median, variance, stddev and percentile: an array or list of them. */
    private void statsArg(Builtin b, Arg a) {
        Type t = readArg(a);
        Type elem = t instanceof Type.ArrayT || t instanceof Type.ListT ? Type.elementOf(t) : null;
        if ((elem == null || !Type.isNumeric(elem)) && !Type.isError(t)) {
            ck.diags.error(Code.E0203, a.span(), b.name + "() needs an array or list of numbers, found " + t);
        }
    }

    /** The one argument of sum, min and max over a collection: an array or list of numbers, whose element type is the result. */
    private Type numbersArg(Builtin b, Arg a) {
        ck.noMut(a);
        return numbersOf(b, a, ck.expr(a.expr(), null));
    }

    /** {@link #numbersArg} for an argument already checked, of type t. */
    private Type numbersOf(Builtin b, Arg a, Type t) {
        Checker.readInPlace(a.expr());
        if (Type.isError(t)) return t;
        Type elem = t instanceof Type.ArrayT || t instanceof Type.ListT ? Type.elementOf(t) : null;
        if (elem == null || !Type.isNumeric(elem)) {
            return ck.error(Code.E0203, a.span(), b.name + "() of one argument needs an array or list of numbers, found " + t,
                b == Builtin.SUM ? null : "for two numbers, write " + b.name + "(a, b)");
        }
        return elem;
    }

    /** The argument of sort and reverse: a `mut` list, array or str. */
    private Type sequenceArg(Call c, Arg a) {
        if (!a.mut()) {
            Type t = ck.expr(a.expr(), null);
            StringBuilder rest = new StringBuilder();
            if (c.builtin == Builtin.FILL || c.builtin == Builtin.ROTATE) {
                for (int i = 1; i < c.args.size(); i++) rest.append(", ").append(ck.exprText(c.args.get(i).expr()));
            }
            ck.missingMut(a, c.name + "() modifies its argument", "write " + c.name + "(mut " + ck.exprText(a.expr()) + rest + ")");
            return t;
        }
        Type t = ck.mutPlace(a.expr());
        if (Type.elementOf(t) == null && !Type.isError(t)) {
            return ck.error(Code.E0203, a.span(), c.name + "() needs a list, array or str, found " + t);
        }
        return t;
    }

    /**
     * The first argument of clear, insert and remove when it is a map or set: checked as a `mut` place, and its
     * type returned. Null for anything else, which the list and str forms then check.
     */
    private Type keyedArg(Call c, Arg a) {
        if (!(a.expr() instanceof Name || a.expr() instanceof FieldAccess || a.expr() instanceof Index)) return null;
        Diagnostics saved = ck.diags;
        ck.diags = new Diagnostics(saved.source());
        Type t = ck.expr(a.expr(), null);
        ck.diags = saved;
        if (!(t instanceof Type.MapT) && !(t instanceof Type.SetT)) return null;
        if (!a.mut()) {
            ck.missingMut(a, c.name + "() modifies its first argument",
                "write " + c.name + "(mut " + ck.exprText(a.expr()) + switch (c.builtin) {
                    case INSERT -> t instanceof Type.MapT ? ", key, value)" : ", x)";
                    case REMOVE -> ", key)";
                    default -> ")";
                });
            return t;
        }
        ck.mutPlace(a.expr());
        return t;
    }

    /** A key, value or element of a map or set: read-only, checked against its type. */
    private void keyArg(Builtin b, Arg a, Type want) {
        Type t = ck.value(a, want);
        if (!Type.assignable(t, want) && !Type.isError(t)) {
            ck.diags.error(Code.E0201, a.span(), b.name + "() needs a " + want + ", found " + t);
        }
    }

    /** The builtins that change a deque: at its ends, or all of it. */
    private static boolean dequeOp(Builtin b) {
        return b == Builtin.PUSH || b == Builtin.PUSH_FRONT || b == Builtin.POP || b == Builtin.POP_FRONT || b == Builtin.CLEAR;
    }

    /** First argument of push/pop/clear: `mut` list or str. */
    private Type collectionArg(Call c, Arg a) {
        if (!a.mut()) {
            Type t = ck.expr(a.expr(), null);
            ck.missingMut(a, c.name + "() modifies its first argument",
                "write " + c.name + "(mut " + ck.exprText(a.expr()) + switch (c.builtin) {
                    case PUSH -> ", value)";
                    case INSERT -> ", i, value)";
                    case REMOVE -> ", i)";
                    default -> ")";
                });
            return t instanceof Type.ListT || t instanceof Type.Str || t instanceof Type.DequeT && dequeOp(c.builtin) ? t : Type.ERROR;
        }
        Type t = ck.mutPlace(a.expr());
        if (t instanceof Type.DequeT && !dequeOp(c.builtin)) {
            return ck.error(Code.E0203, a.span(), c.name + "() needs a list or str, found " + t,
                "a deque changes at its ends only: push, push_front, pop, pop_front and clear, and q[i] = v");
        }
        if (!(t instanceof Type.ListT) && !(t instanceof Type.Str) && !(t instanceof Type.DequeT) && !Type.isError(t)) {
            return ck.error(Code.E0203, a.span(), c.name + "() needs a list or str, found " + t,
                t instanceof Type.ArrayT ? "arrays have a fixed length; use list[T; N] for a growable collection"
                    : t instanceof Type.MapT ? "add to a map with m[key] = value or insert(mut m, key, value)"
                    : t instanceof Type.SetT ? "add to a set with insert(mut s, x)" : null);
        }
        return t;
    }
}
