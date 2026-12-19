package alang.verify;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.util.*;
import org.junit.jupiter.api.Test;

class ProverTest {
    private static final Linear X = Linear.var(0);
    private static final Linear Y = Linear.var(1);
    private static final Linear Z = Linear.var(2);

    private static Linear c(long v) {
        return Linear.constant(v);
    }

    private static Prover.Outcome prove(Formula goal, Formula... facts) {
        return new Prover().prove(List.of(facts), goal);
    }

    @Test
    void provesWhatFollows() {
        // 0 <= x <= 10 implies x + 5 <= 15
        assertEquals(Prover.Status.PROVED, prove(Formula.le(X.plus(5), c(15)), Formula.between(X, BigInteger.ZERO, BigInteger.TEN)).status());
        // x < y and y < z implies x + 2 <= z
        assertEquals(Prover.Status.PROVED, prove(Formula.le(X.plus(2), Z), Formula.lt(X, Y), Formula.lt(Y, Z)).status());
    }

    @Test
    void refutesWithARealModel() {
        Formula fact = Formula.between(X, BigInteger.ZERO, BigInteger.TEN);
        Prover.Outcome o = prove(Formula.le(X.plus(5), c(14)), fact);
        assertEquals(Prover.Status.REFUTED, o.status());
        assertEquals(BigInteger.TEN, o.model().get(0));
    }

    @Test
    void usesIntegrality() {
        // 2x == 2y + 1 has no integer solution
        assertEquals(Prover.Status.PROVED, prove(Formula.FALSE, Formula.eq(X.times(BigInteger.TWO), Y.times(BigInteger.TWO).plus(1))).status());
        // 1 <= 3x <= 2 has rational solutions only
        assertEquals(Prover.Status.PROVED, prove(Formula.FALSE,
            Formula.le(c(1), X.times(BigInteger.valueOf(3))), Formula.le(X.times(BigInteger.valueOf(3)), c(2))).status());
    }

    @Test
    void splitsCases() {
        // (x >= 0 and y == x) or (x < 0 and y == -x) implies y >= 0
        Formula abs = Formula.or(Formula.and(Formula.ge(X), Formula.eq(Y, X)), Formula.and(Formula.lt(X, c(0)), Formula.eq(Y, X.negate())));
        assertEquals(Prover.Status.PROVED, prove(Formula.ge(Y), abs).status());
        Prover.Outcome o = prove(Formula.ge(Y.plus(-1)), abs);
        assertEquals(Prover.Status.REFUTED, o.status());
        assertTrue(abs.holds(o.model()));
        assertFalse(Formula.ge(Y.plus(-1)).holds(o.model()));
    }

    @Test
    void anUnrelatedContradictionMakesTheGoalVacuous() {
        assertEquals(Prover.Status.PROVED, prove(Formula.ge(X), Formula.lt(Y, c(0)), Formula.ge(Y)).status());
    }

    @Test
    void boundsATerm() {
        Formula facts = Formula.and(Formula.between(X, BigInteger.ONE, BigInteger.valueOf(4)), Formula.between(Y, BigInteger.ZERO, BigInteger.TWO));
        BigInteger[] b = new Prover().bounds(List.of(facts), X.plus(Y));
        assertArrayEquals(new BigInteger[] {BigInteger.ONE, BigInteger.valueOf(6)}, b);
        BigInteger[] open = new Prover().bounds(List.of(Formula.ge(X)), X);
        assertEquals(BigInteger.ZERO, open[0]);
        assertNull(open[1]);
    }

    @Test
    void aSmallBudgetGivesUnknownNotAWrongAnswer() {
        List<Formula> facts = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            Linear v = Linear.var(10 + i);
            facts.add(Formula.or(Formula.eq(v, c(0)), Formula.eq(v, c(1))));
            facts.add(Formula.between(v, BigInteger.ZERO, BigInteger.ONE));
        }
        Linear sum = Linear.ZERO;
        for (int i = 0; i < 12; i++) sum = sum.plus(Linear.var(10 + i));
        Prover.Outcome o = new Prover(50).prove(facts, Formula.le(sum, c(5)));
        assertNotEquals(Prover.Status.PROVED, o.status());
        assertEquals(Prover.Status.PROVED, new Prover().prove(facts, Formula.le(sum, c(12))).status());
    }
}
