package alang.verify;

import java.math.BigInteger;
import java.util.*;

/**
 * A formula of linear integer arithmetic, in negation normal form: atoms {@code t >= 0} and {@code t == 0}, joined by
 * and and or. The factories simplify as they build: constant atoms become true or false, and nested ands and ors are
 * flattened.
 */
sealed interface Formula {
    Formula TRUE = new Const(true);
    Formula FALSE = new Const(false);

    record Const(boolean value) implements Formula {
        @Override
        public String toString() {
            return Boolean.toString(value);
        }
    }

    /** {@code term >= 0}, or {@code term == 0} when {@code eq}. */
    record Atom(Linear term, boolean eq) implements Formula {
        @Override
        public String toString() {
            return term + (eq ? " == 0" : " >= 0");
        }
    }

    record And(List<Formula> parts) implements Formula {
        @Override
        public String toString() {
            return join(parts, " and ");
        }
    }

    record Or(List<Formula> parts) implements Formula {
        @Override
        public String toString() {
            return join(parts, " or ");
        }
    }

    private static String join(List<Formula> parts, String sep) {
        StringJoiner j = new StringJoiner(sep, "(", ")");
        for (Formula p : parts) j.add(p.toString());
        return j.toString();
    }

    // ---------------------------------------------------------------- factories

    /** {@code t >= 0}. */
    static Formula ge(Linear t) {
        if (t.isConstant()) return of(t.constant().signum() >= 0);
        return new Atom(t, false);
    }

    /** {@code t == 0}. */
    static Formula eq(Linear t) {
        if (t.isConstant()) return of(t.constant().signum() == 0);
        return new Atom(t, true);
    }

    /** {@code a <= b}. */
    static Formula le(Linear a, Linear b) {
        return ge(b.minus(a));
    }

    /** {@code a < b}, which over the integers is {@code a + 1 <= b}. */
    static Formula lt(Linear a, Linear b) {
        return ge(b.minus(a).plus(BigInteger.ONE.negate()));
    }

    static Formula eq(Linear a, Linear b) {
        return eq(a.minus(b));
    }

    static Formula ne(Linear a, Linear b) {
        return eq(a, b).negate();
    }

    /** {@code lo <= t <= hi}. */
    static Formula between(Linear t, BigInteger lo, BigInteger hi) {
        return and(le(Linear.constant(lo), t), le(t, Linear.constant(hi)));
    }

    static Formula of(boolean b) {
        return b ? TRUE : FALSE;
    }

    static Formula and(Formula... parts) {
        return and(Arrays.asList(parts));
    }

    static Formula and(List<Formula> parts) {
        List<Formula> out = new ArrayList<>();
        for (Formula p : parts) {
            switch (p) {
                case Const c when c.value -> { }
                case Const c -> {
                    return FALSE;
                }
                case And a -> out.addAll(a.parts);
                default -> out.add(p);
            }
        }
        if (out.isEmpty()) return TRUE;
        return out.size() == 1 ? out.get(0) : new And(List.copyOf(out));
    }

    static Formula or(Formula... parts) {
        return or(Arrays.asList(parts));
    }

    static Formula or(List<Formula> parts) {
        List<Formula> out = new ArrayList<>();
        for (Formula p : parts) {
            switch (p) {
                case Const c when c.value -> {
                    return TRUE;
                }
                case Const c -> { }
                case Or o -> out.addAll(o.parts);
                default -> out.add(p);
            }
        }
        if (out.isEmpty()) return FALSE;
        return out.size() == 1 ? out.get(0) : new Or(List.copyOf(out));
    }

    /** {@code a implies b}. */
    static Formula implies(Formula a, Formula b) {
        return or(a.negate(), b);
    }

    /** {@code a == b} for two formulas. */
    static Formula iff(Formula a, Formula b) {
        return or(and(a, b), and(a.negate(), b.negate()));
    }

    /** The negation, still in negation normal form. */
    default Formula negate() {
        return switch (this) {
            case Const c -> of(!c.value);
            // not (t >= 0) is t <= -1, that is -t - 1 >= 0
            case Atom a when !a.eq -> ge(a.term.negate().plus(BigInteger.ONE.negate()));
            // not (t == 0) is t >= 1 or t <= -1
            case Atom a -> or(ge(a.term.plus(BigInteger.ONE.negate())), ge(a.term.negate().plus(BigInteger.ONE.negate())));
            case And a -> or(a.parts.stream().map(Formula::negate).toList());
            case Or o -> and(o.parts.stream().map(Formula::negate).toList());
        };
    }

    /** Whether the formula holds where each variable has its value in {@code model} (0 if it has none). */
    default boolean holds(Map<Integer, BigInteger> model) {
        return switch (this) {
            case Const c -> c.value;
            case Atom a -> a.eq ? a.term.eval(model).signum() == 0 : a.term.eval(model).signum() >= 0;
            case And a -> a.parts.stream().allMatch(p -> p.holds(model));
            case Or o -> o.parts.stream().anyMatch(p -> p.holds(model));
        };
    }

    /** Adds the variables of the formula to {@code out}. */
    default void collectVars(Set<Integer> out) {
        switch (this) {
            case Const c -> { }
            case Atom a -> out.addAll(a.term.vars());
            case And a -> a.parts.forEach(p -> p.collectVars(out));
            case Or o -> o.parts.forEach(p -> p.collectVars(out));
        }
    }

    /** The formula with {@code v} replaced by {@code by}. */
    default Formula substitute(int v, Linear by) {
        return switch (this) {
            case Const c -> c;
            case Atom a -> a.eq ? eq(a.term.substitute(v, by)) : ge(a.term.substitute(v, by));
            case And a -> and(a.parts.stream().map(p -> p.substitute(v, by)).toList());
            case Or o -> or(o.parts.stream().map(p -> p.substitute(v, by)).toList());
        };
    }
}
