package alang.verify;

import java.math.BigInteger;
import java.util.*;

/**
 * A linear term over integer variables, {@code c + a1*x1 + ... + an*xn}, with arbitrary-precision coefficients.
 * Immutable; two terms are equal exactly when they have the same coefficients, as the variables are kept in order.
 */
public final class Linear {
    static final Linear ZERO = new Linear(new TreeMap<>(), BigInteger.ZERO);
    static final Linear ONE = constant(BigInteger.ONE);

    /** The coefficient of each variable, none of them zero, in the order of the variables. */
    private final TreeMap<Integer, BigInteger> coef;
    private final BigInteger constant;

    private Linear(TreeMap<Integer, BigInteger> coef, BigInteger constant) {
        this.coef = coef;
        this.constant = constant;
    }

    static Linear constant(BigInteger c) {
        return new Linear(new TreeMap<>(), c);
    }

    static Linear constant(long c) {
        return constant(BigInteger.valueOf(c));
    }

    static Linear var(int v) {
        TreeMap<Integer, BigInteger> m = new TreeMap<>();
        m.put(v, BigInteger.ONE);
        return new Linear(m, BigInteger.ZERO);
    }

    BigInteger constant() {
        return constant;
    }

    boolean isConstant() {
        return coef.isEmpty();
    }

    BigInteger coef(int v) {
        return coef.getOrDefault(v, BigInteger.ZERO);
    }

    /** The variables, in order. */
    Set<Integer> vars() {
        return Collections.unmodifiableSet(coef.keySet());
    }

    /** The variables with their coefficients, in order. */
    Map<Integer, BigInteger> coefficients() {
        return Collections.unmodifiableMap(coef);
    }

    Linear plus(Linear o) {
        TreeMap<Integer, BigInteger> m = new TreeMap<>(coef);
        for (Map.Entry<Integer, BigInteger> e : o.coef.entrySet()) {
            BigInteger s = m.getOrDefault(e.getKey(), BigInteger.ZERO).add(e.getValue());
            if (s.signum() == 0) m.remove(e.getKey());
            else m.put(e.getKey(), s);
        }
        return new Linear(m, constant.add(o.constant));
    }

    Linear plus(BigInteger c) {
        return new Linear(coef, constant.add(c));
    }

    Linear plus(long c) {
        return plus(BigInteger.valueOf(c));
    }

    Linear minus(Linear o) {
        return plus(o.negate());
    }

    Linear negate() {
        return times(BigInteger.ONE.negate());
    }

    Linear times(BigInteger k) {
        if (k.signum() == 0) return ZERO;
        TreeMap<Integer, BigInteger> m = new TreeMap<>();
        for (Map.Entry<Integer, BigInteger> e : coef.entrySet()) m.put(e.getKey(), e.getValue().multiply(k));
        return new Linear(m, constant.multiply(k));
    }

    /** The term with every coefficient and the constant divided by d, which must divide each exactly. */
    Linear divideExactly(BigInteger d) {
        TreeMap<Integer, BigInteger> m = new TreeMap<>();
        for (Map.Entry<Integer, BigInteger> e : coef.entrySet()) m.put(e.getKey(), e.getValue().divide(d));
        return new Linear(m, constant.divide(d));
    }

    /** The term with the same coefficients and another constant. */
    Linear withConstant(BigInteger c) {
        return new Linear(coef, c);
    }

    /** The term with {@code v} replaced by {@code by}. */
    Linear substitute(int v, Linear by) {
        BigInteger a = coef.get(v);
        if (a == null) return this;
        TreeMap<Integer, BigInteger> m = new TreeMap<>(coef);
        m.remove(v);
        return new Linear(m, constant).plus(by.times(a));
    }

    /** The greatest common divisor of the coefficients of the variables; zero for a constant. */
    BigInteger gcd() {
        BigInteger g = BigInteger.ZERO;
        for (BigInteger a : coef.values()) g = g.gcd(a);
        return g;
    }

    /** The value of the term where each variable has its value in {@code model}, or 0 if it has none. */
    BigInteger eval(Map<Integer, BigInteger> model) {
        BigInteger s = constant;
        for (Map.Entry<Integer, BigInteger> e : coef.entrySet()) {
            s = s.add(e.getValue().multiply(model.getOrDefault(e.getKey(), BigInteger.ZERO)));
        }
        return s;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Linear l && constant.equals(l.constant) && coef.equals(l.coef);
    }

    @Override
    public int hashCode() {
        return coef.hashCode() * 31 + constant.hashCode();
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<Integer, BigInteger> e : coef.entrySet()) {
            BigInteger a = e.getValue();
            if (sb.length() > 0) sb.append(a.signum() < 0 ? " - " : " + ");
            else if (a.signum() < 0) sb.append('-');
            if (!a.abs().equals(BigInteger.ONE)) sb.append(a.abs()).append('*');
            sb.append('x').append(e.getKey());
        }
        if (sb.length() == 0) return constant.toString();
        if (constant.signum() != 0) sb.append(constant.signum() < 0 ? " - " : " + ").append(constant.abs());
        return sb.toString();
    }

    /** floor(a / b) for b > 0. */
    static BigInteger floorDiv(BigInteger a, BigInteger b) {
        BigInteger[] qr = a.divideAndRemainder(b);
        return qr[1].signum() < 0 ? qr[0].subtract(BigInteger.ONE) : qr[0];
    }

    /** ceil(a / b) for b > 0. */
    static BigInteger ceilDiv(BigInteger a, BigInteger b) {
        return floorDiv(a.negate(), b).negate();
    }
}
