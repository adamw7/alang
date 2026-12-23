package alang.interp;

import alang.types.PrimKind;

/**
 * The hints of the traps that one fix answers: what to check or change at the place that trapped, with the
 * names the program used there where the interpreter knows them. A trap without one shows its code's
 * explanation ({@link alang.diag.Code#explanation}). The fuzzer and the tools' callers read these, so each
 * names the builtin or the contract that handles the input instead of trapping on it.
 */
final class TrapHints {
    private TrapHints() {}

    /** The source text of an argument, or {@code fallback} when the interpreter has none. */
    private static String or(String name, String fallback) {
        return name == null || name.isEmpty() || name.equals("?") ? fallback : name;
    }

    /** An expression to put beside an operator: a number, name, field, call or index as it is, anything else in parentheses. */
    private static String operand(String e) {
        return e.matches("[0-9]+") || primary(e) ? e : "(" + e + ")";
    }

    /**
     * Whether {@code e} needs no parentheses to be an operand: a name, a call or an index, as `n`, `p.x`, `len(xs)`,
     * `xs[i].qty`; outside brackets and quotes it holds nothing but names, dots and the brackets themselves.
     */
    private static boolean primary(String e) {
        if (e.isEmpty() || !(Character.isLetter(e.charAt(0)) || e.charAt(0) == '_')) return false;
        int depth = 0;
        for (int i = 0; i < e.length(); i++) {
            char c = e.charAt(i);
            if (c == '"' || c == '\'') {
                // A string or character literal: up to its closing quote, over escapes.
                int j = i + 1;
                while (j < e.length() && e.charAt(j) != c) j += e.charAt(j) == '\\' ? 2 : 1;
                if (j >= e.length() || depth == 0) return false;
                i = j;
            } else if (c == '(' || c == '[') {
                depth++;
            } else if (c == ')' || c == ']') {
                if (--depth < 0) return false;
            } else if (depth == 0 && !(Character.isLetterOrDigit(c) || c == '_' || c == '.')) {
                return false;
            }
        }
        return depth == 0;
    }

    static String overflow(String op, PrimKind k) {
        String type = k.name;
        if (k.wide() && (op.equals("+") || op.equals("-") || op.equals("*"))) {
            return "the result of `" + op + "` is beyond " + type + ", the widest integer type: bound the inputs with `requires`";
        }
        return switch (op) {
            case "+" -> "check before adding: checked_add(a, b) is Option.None on overflow; or bound the inputs with "
                + "`requires`, or use a type wider than " + type + " (wrapping_add or saturating_add when that is meant)";
            case "-" -> "check before subtracting: checked_sub(a, b) is Option.None on overflow; or bound the inputs with "
                + "`requires`, or use a type wider than " + type + (k.signed ? "" : " (an unsigned result cannot be negative: "
                + "abs_diff(a, b) is the distance)");
            case "*" -> "check before multiplying: checked_mul(a, b) is Option.None on overflow; or bound the inputs with "
                + "`requires`, or use a type wider than " + type + " (mul_mod(a, b, m) for a product modulo m)";
            case "abs" -> "abs(" + type + ".MIN) has no " + type + " value: check `x != " + type + ".MIN` first, "
                + "or bound x with `requires`";
            case "/" -> type + ".MIN / -1 has no " + type + " value: check for it first, or bound the inputs with `requires`";
            case "pow" -> "pow(x, n) grows fast: checked_pow(x, n) is Option.None on overflow; or bound x and n with `requires`, or use pow_mod(x, n, m) for a power modulo m";
            default -> "bound the inputs with `requires`, check before computing, or use a type wider than " + type;
        };
    }

    /** The hint of `-x` overflowing, which only the minimum of a signed type does. */
    static String negation(PrimKind k) {
        String type = k.name;
        return "-" + type + ".MIN has no " + type + " value: check `x != " + type + ".MIN` first, bound x with "
            + "`requires`, or use a type wider than " + type + " (checked_sub(0, x) is Option.None on overflow)";
    }

    static String divisionByZero(String divisor) {
        if (divisor == null || divisor.isEmpty() || divisor.equals("?")) {
            return "check that the divisor is not 0 first, or require it of the caller with `requires`";
        }
        String d = operand(divisor);
        return "check `" + d + " != 0` first, or require it of the caller with `requires " + d + " != 0`";
    }

    static String index(String index, String container) {
        String i = operand(or(index, "i"));
        String xs = or(container, "xs");
        return "check `0 <= " + i + " and " + i + " < len(" + xs + ")` first, or loop with `for i, x in " + xs + "`; "
            + "first(" + xs + ") and last(" + xs + ") are an Option";
    }

    static String missingKey() {
        return "m[k] needs the key: use get_or(m, k, default) or get(m, k), an Option, or check `contains(m, k)` first";
    }

    static String pushFull(String container) {
        String xs = or(container, "xs");
        return "check `len(" + xs + ") < cap(" + xs + ")` before the push, give " + xs + " a capacity as large as "
            + "its input can make it, or bound the input with `requires`";
    }

    static String appendFull(String container) {
        String s = or(container, "s");
        return "give " + s + " a larger str capacity, or check that the text fits first: `len(" + s
            + ") + len(text) <= cap(" + s + ")`";
    }

    static String insertFull(String kind) {
        return switch (kind) {
            case "map" -> "`m[k] = v` adds a key when k is new: check `contains(m, k) or len(m) < cap(m)` first, or "
                + "give the map one entry for every key its input can hold";
            case "set" -> "insert adds x when it is new: check `contains(s, x) or len(s) < cap(s)` first, or give the "
                + "set room for every value its input can hold";
            default -> "check `len(xs) < cap(xs)` before insert, or give it a larger capacity";
        };
    }

    static String extendFull(String container) {
        String xs = or(container, "xs");
        return "check `len(" + xs + ") + len(ys) <= cap(" + xs + ")` before extend, or give " + xs + " a larger capacity";
    }

    static String narrow(String type, int cap, boolean str, String arg) {
        String v = or(arg, str ? "s" : "xs");
        String x = operand(v);
        return str
            ? "check `len(" + v + ") <= " + cap + "` before " + type + "(" + v + "), or keep the part that fits: "
                + type + "(" + x + "[0..min(len(" + v + "), " + cap + ")])"
            : "check `len(" + v + ") <= " + cap + "` before " + type + "(" + v + "), or give the target a larger capacity";
    }

    static String numberText(String type, boolean real) {
        return real
            ? "an f64 can print as up to 311 digits: bound it with `requires` (one up to 1e15 fits in str[24]), "
                + "or give the text more than the capacity of " + type
            : "an integer prints as up to 20 bytes (i64.MIN): use str[24], not " + type;
    }

    static String pieces(String builtin) {
        return switch (builtin) {
            case "split" -> "on input, use try_split(mut parts, s, sep), which is false instead of a trap when the pieces "
                + "do not fit, or `for p in split(s, sep) { }`, which builds no list";
            case "words" -> "on input, use try_words(mut parts, s), which is false instead of a trap when the words do "
                + "not fit, or `for w in words(s) { }`, which builds no list";
            case "split_csv" -> "on input, use try_split_csv(mut fields, s, sep), which is false instead of a trap when "
                + "the fields do not fit";
            default -> "give the list, and its strs, the room the input can need, or bound the input with `requires`";
        };
    }

    static String resultText(String builtin) {
        return "give the result of " + builtin + " a larger str capacity, or bound its input with `requires`";
    }

    static String stdin(String param, long cap) {
        return "the input is more than the " + cap + " bytes of `" + param + "`: give fn main a larger str (up to "
            + "str[1048576]), and go through it with `for line in split(" + param + ", '\\n') { }`";
    }

    static String loopLimit() {
        return "raise the limit to the most iterations the loop can need (often the length of its input), or make "
            + "sure every iteration moves the condition toward false";
    }

    static String emptyPop(String builtin, String container) {
        String xs = or(container, "xs");
        return "check `len(" + xs + ") > 0` before " + builtin + ", or loop with `while len(" + xs + ") > 0 limit N { }`";
    }

    static String precondition(String fn) {
        return "the caller broke the contract of `" + fn + "`: check the arguments first and handle the other case, "
            + "or, if the contract is wrong, change the `requires` clause";
    }
}
