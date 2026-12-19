package alang.verify;

import java.math.BigInteger;
import java.util.*;

/**
 * A decision procedure for linear integer arithmetic, written for the verifier: deterministic, with no dependency and
 * no clock. It proves a goal from facts by showing that the facts and the goal's negation have no integer solution.
 *
 * <p>Ands and ors are split case by case (a branch whose atoms already contradict is dropped, and a model of the atoms
 * that already satisfies the ors ends the search). Each conjunction of atoms goes to Fourier-Motzkin elimination over
 * the integers: equalities with a coefficient of one are solved and substituted; every inequality is divided by the
 * gcd of its coefficients with its constant rounded down, which is exact over the integers and cuts off the rational
 * solutions between them. A contradiction found so is a proof. A conjunction that elimination cannot refute gets a
 * model by back substitution, an integer within the bounds of each variable in turn, which is then checked against
 * every atom; so every model reported is a real one. Where no integer fits, or the work passes the budget, the answer
 * is unknown: never a wrong proof, at worst a missed one.
 */
final class Prover {
    enum Status { PROVED, REFUTED, UNKNOWN }

    /** A goal's outcome; for REFUTED, the values of the variables in a case where the facts hold and the goal fails. */
    record Outcome(Status status, Map<Integer, BigInteger> model) {}

    /** The steps one question may take: atoms read, constraints combined, branches tried. */
    static final int DEFAULT_BUDGET = 200_000;
    /** The most inequalities elimination may hold at once. */
    private static final int MAX_ROWS = 4_000;

    private final int budget;
    private int steps;

    Prover() {
        this(DEFAULT_BUDGET);
    }

    Prover(int budget) {
        this.budget = budget;
    }

    /** The budget ran out. */
    private static final class Exhausted extends RuntimeException {
        Exhausted() {
            super(null, null, false, false);
        }
    }

    private void spend(int n) {
        steps += n;
        if (steps > budget) throw new Exhausted();
    }

    // ================================================================ questions

    /** Whether {@code goal} holds wherever every fact does. */
    Outcome prove(List<Formula> facts, Formula goal) {
        steps = 0;
        Formula negated = goal.negate();
        Set<Integer> vars = new HashSet<>();
        negated.collectVars(vars);
        List<Formula> relevant = new ArrayList<>();
        List<Formula> rest = new ArrayList<>();
        cone(facts, vars, relevant, rest);
        relevant.add(negated);
        try {
            Sat first = sat(relevant);
            if (first.status == Sat.Kind.UNSAT) return new Outcome(Status.PROVED, null);
            // The rest shares no variable with the goal: the goal fails where both are satisfiable, and holds
            // vacuously where the rest alone is not (the path cannot be taken).
            Sat second = sat(rest);
            if (second.status == Sat.Kind.UNSAT) return new Outcome(Status.PROVED, null);
            if (first.status == Sat.Kind.SAT && second.status == Sat.Kind.SAT) {
                Map<Integer, BigInteger> model = new HashMap<>(second.model);
                model.putAll(first.model);
                return new Outcome(Status.REFUTED, model);
            }
            return new Outcome(Status.UNKNOWN, null);
        } catch (Exhausted e) {
            return new Outcome(Status.UNKNOWN, null);
        }
    }

    /**
     * The least and greatest values {@code term} takes where every fact holds: {lo, hi}, either null where there is no
     * bound or none was found in the budget. Both are null where the facts cannot hold together, as nothing is then
     * worth bounding.
     */
    BigInteger[] bounds(List<Formula> facts, Linear term) {
        steps = 0;
        if (term.isConstant()) return new BigInteger[] {term.constant(), term.constant()};
        Set<Integer> vars = new HashSet<>(term.vars());
        List<Formula> relevant = new ArrayList<>();
        cone(facts, vars, relevant, new ArrayList<>());
        int keep = maxVar(relevant, term) + 1;
        relevant.add(Formula.eq(Linear.var(keep).minus(term)));
        Range acc = new Range();
        try {
            boundsSearch(new ArrayList<>(), relevant, keep, acc);
        } catch (Exhausted e) {
            return new BigInteger[] {null, null};
        }
        if (!acc.any) return new BigInteger[] {null, null};
        return new BigInteger[] {acc.loUnbounded ? null : acc.lo, acc.hiUnbounded ? null : acc.hi};
    }

    private static int maxVar(List<Formula> fs, Linear term) {
        Set<Integer> all = new HashSet<>(term.vars());
        for (Formula f : fs) f.collectVars(all);
        int m = 0;
        for (int v : all) m = Math.max(m, v);
        return m;
    }

    /**
     * Splits {@code facts} into those connected to {@code vars} through shared variables, transitively, and the rest.
     * A fact without variables (true or false) counts as connected.
     */
    private static void cone(List<Formula> facts, Set<Integer> vars, List<Formula> relevant, List<Formula> rest) {
        List<Set<Integer>> factVars = new ArrayList<>();
        for (Formula f : facts) {
            Set<Integer> s = new HashSet<>();
            f.collectVars(s);
            factVars.add(s);
        }
        boolean[] in = new boolean[facts.size()];
        boolean changed = true;
        while (changed) {
            changed = false;
            for (int i = 0; i < facts.size(); i++) {
                if (in[i]) continue;
                Set<Integer> s = factVars.get(i);
                if (s.isEmpty() || !Collections.disjoint(s, vars)) {
                    in[i] = true;
                    vars.addAll(s);
                    changed = true;
                }
            }
        }
        for (int i = 0; i < facts.size(); i++) (in[i] ? relevant : rest).add(facts.get(i));
    }

    // ================================================================ splitting

    private record Sat(Kind status, Map<Integer, BigInteger> model) {
        enum Kind { SAT, UNSAT, UNKNOWN }

        static final Sat UNSAT = new Sat(Kind.UNSAT, null);
        static final Sat UNKNOWN = new Sat(Kind.UNKNOWN, null);
    }

    /** Whether the conjunction of {@code fs} has an integer solution. */
    private Sat sat(List<Formula> fs) {
        return search(new ArrayList<>(), fs);
    }

    private Sat search(List<Formula.Atom> atomsIn, List<Formula> pending) {
        spend(1);
        List<Formula.Atom> atoms = new ArrayList<>(atomsIn);
        List<Formula.Or> ors = new ArrayList<>();
        if (!flatten(pending, atoms, ors)) return Sat.UNSAT;
        Sat r = new Elimination(atoms, -1).solve();
        if (r.status == Sat.Kind.UNSAT || ors.isEmpty()) return r;
        Formula.Or pick = null;
        if (r.status == Sat.Kind.SAT) {
            for (Formula.Or o : ors) {
                if (!o.holds(r.model)) {
                    pick = o;
                    break;
                }
            }
            if (pick == null) return r;
        } else {
            for (Formula.Or o : ors) if (pick == null || o.parts().size() < pick.parts().size()) pick = o;
        }
        List<Formula> others = new ArrayList<>(ors);
        others.remove(pick);
        boolean unknown = false;
        for (Formula part : pick.parts()) {
            List<Formula> next = new ArrayList<>(others.size() + 1);
            next.add(part);
            next.addAll(others);
            Sat s = search(atoms, next);
            if (s.status == Sat.Kind.SAT) return s;
            if (s.status == Sat.Kind.UNKNOWN) unknown = true;
        }
        return unknown ? Sat.UNKNOWN : Sat.UNSAT;
    }

    /** Adds the atoms of {@code fs} to {@code atoms} and its ors to {@code ors}; false where one of them is false. */
    private static boolean flatten(List<Formula> fs, List<Formula.Atom> atoms, List<Formula.Or> ors) {
        Deque<Formula> work = new ArrayDeque<>(fs);
        while (!work.isEmpty()) {
            switch (work.pop()) {
                case Formula.Const c -> {
                    if (!c.value()) return false;
                }
                case Formula.Atom a -> atoms.add(a);
                case Formula.And a -> a.parts().forEach(work::push);
                case Formula.Or o -> ors.add(o);
            }
        }
        return true;
    }

    /** The bounds of {@code keep} found so far, over every branch that can hold. */
    private static final class Range {
        boolean any;
        boolean loUnbounded;
        boolean hiUnbounded;
        BigInteger lo;
        BigInteger hi;

        void add(BigInteger l, BigInteger h) {
            if (!any) {
                any = true;
                loUnbounded = l == null;
                hiUnbounded = h == null;
                lo = l;
                hi = h;
                return;
            }
            if (l == null) loUnbounded = true;
            else if (!loUnbounded) lo = lo.min(l);
            if (h == null) hiUnbounded = true;
            else if (!hiUnbounded) hi = hi.max(h);
        }
    }

    private void boundsSearch(List<Formula.Atom> atomsIn, List<Formula> pending, int keep, Range acc) {
        spend(1);
        List<Formula.Atom> atoms = new ArrayList<>(atomsIn);
        List<Formula.Or> ors = new ArrayList<>();
        if (!flatten(pending, atoms, ors)) return;
        Elimination e = new Elimination(atoms, keep);
        Sat r = e.solve();
        if (r.status == Sat.Kind.UNSAT) return;
        if (ors.isEmpty()) {
            acc.add(e.keepLo, e.keepHi);
            return;
        }
        // Unbounded already on both sides: no branch can widen it.
        if (acc.any && acc.loUnbounded && acc.hiUnbounded) return;
        Formula.Or pick = ors.get(0);
        List<Formula> others = new ArrayList<>(ors.subList(1, ors.size()));
        for (Formula part : pick.parts()) {
            List<Formula> next = new ArrayList<>(others.size() + 1);
            next.add(part);
            next.addAll(others);
            boundsSearch(atoms, next, keep, acc);
        }
    }

    // ================================================================ elimination

    /** Fourier-Motzkin elimination of one conjunction of atoms, keeping variable {@code keep} (-1: none). */
    private final class Elimination {
        private final List<Formula.Atom> atoms;
        private final int keep;
        /** The bounds of keep once every other variable is gone: null where there is none. */
        BigInteger keepLo;
        BigInteger keepHi;
        /** Variables solved from an equality, with what they equal, in the order they were solved. */
        private final LinkedHashMap<Integer, Linear> defs = new LinkedHashMap<>();
        /** For each variable eliminated, in order: the constraints that held it when it was eliminated. */
        private final List<Map.Entry<Integer, List<Linear>>> stages = new ArrayList<>();

        Elimination(List<Formula.Atom> atoms, int keep) {
            this.atoms = atoms;
            this.keep = keep;
        }

        Sat solve() {
            spend(atoms.size());
            List<Linear> eqs = new ArrayList<>();
            List<Linear> ineqs = new ArrayList<>();
            for (Formula.Atom a : atoms) (a.eq() ? eqs : ineqs).add(a.term());
            for (int round = 0; ; round++) {
                if (!substituteEqualities(eqs, ineqs)) return Sat.UNSAT;
                ineqs = tighten(ineqs);
                if (ineqs == null) return Sat.UNSAT;
                // Two opposite inequalities, t >= 0 and -t >= 0, are the equality t == 0: solving it is exact.
                List<Linear> found = round < 8 ? equalitiesAmong(ineqs) : List.of();
                if (found.isEmpty()) break;
                eqs.addAll(found);
            }
            for (Linear e : eqs) {
                ineqs.add(e);
                ineqs.add(e.negate());
            }
            ineqs = tighten(ineqs);
            if (ineqs == null) return Sat.UNSAT;
            while (true) {
                int v = pickVariable(ineqs);
                if (v < 0) break;
                ineqs = eliminate(v, ineqs);
                if (ineqs == null) return Sat.UNSAT;
            }
            if (keep >= 0) {
                for (Linear c : ineqs) {
                    BigInteger a = c.coef(keep);
                    if (a.signum() > 0) {
                        BigInteger lo = Linear.ceilDiv(c.constant().negate(), a);
                        keepLo = keepLo == null ? lo : keepLo.max(lo);
                    } else if (a.signum() < 0) {
                        BigInteger hi = Linear.floorDiv(c.constant(), a.negate());
                        keepHi = keepHi == null ? hi : keepHi.min(hi);
                    }
                }
                if (keepLo != null && keepHi != null && keepLo.compareTo(keepHi) > 0) return Sat.UNSAT;
                return Sat.UNKNOWN;
            }
            return model();
        }

        /**
         * Solves each equality that has a variable with coefficient 1 or -1 for it, and substitutes it everywhere;
         * leaves the others in {@code eqs}. False where an equality has no integer solution.
         */
        private boolean substituteEqualities(List<Linear> eqs, List<Linear> ineqs) {
            boolean progress = true;
            while (progress) {
                progress = false;
                for (int i = 0; i < eqs.size(); i++) {
                    Linear e = normalizeEq(eqs.get(i));
                    if (e == null) return false;
                    if (e.isConstant()) {
                        eqs.remove(i--);
                        continue;
                    }
                    eqs.set(i, e);
                    int v = unitVariable(e);
                    if (v < 0) continue;
                    spend(eqs.size() + ineqs.size());
                    // a*v + rest == 0 with a = 1 or -1: v = -a * rest.
                    BigInteger a = e.coef(v);
                    Linear def = e.substitute(v, Linear.ZERO).times(a.negate());
                    eqs.remove(i);
                    eqs.replaceAll(x -> x.substitute(v, def));
                    ineqs.replaceAll(x -> x.substitute(v, def));
                    defs.replaceAll((k, d) -> d.substitute(v, def));
                    defs.put(v, def);
                    progress = true;
                    break;
                }
            }
            return true;
        }

        private int unitVariable(Linear e) {
            for (Map.Entry<Integer, BigInteger> c : e.coefficients().entrySet()) {
                if (c.getKey() != keep && c.getValue().abs().equals(BigInteger.ONE)) return c.getKey();
            }
            return -1;
        }

        /** {@code t == 0} divided by the gcd of its coefficients; null where it has no integer solution. */
        private Linear normalizeEq(Linear t) {
            if (t.isConstant()) return t.constant().signum() == 0 ? t : null;
            BigInteger g = t.gcd();
            if (t.constant().mod(g).signum() != 0) return null;
            return g.equals(BigInteger.ONE) ? t : t.divideExactly(g);
        }

        /**
         * Each inequality divided by the gcd of its coefficients, its constant rounded down; true ones dropped, and of
         * those with the same coefficients only the strongest kept. Null where one is false.
         */
        private List<Linear> tighten(List<Linear> ineqs) {
            Map<Map<Integer, BigInteger>, Linear> best = new LinkedHashMap<>();
            for (Linear t : ineqs) {
                if (t.isConstant()) {
                    if (t.constant().signum() < 0) return null;
                    continue;
                }
                BigInteger g = t.gcd();
                Linear n = g.equals(BigInteger.ONE) ? t
                    : t.withConstant(Linear.floorDiv(t.constant(), g).multiply(g)).divideExactly(g);
                Linear old = best.get(n.coefficients());
                if (old == null || n.constant().compareTo(old.constant()) < 0) best.put(n.coefficients(), n);
            }
            for (Linear t : best.values()) {
                Linear opposite = best.get(t.negate().coefficients());
                if (opposite != null && t.constant().add(opposite.constant()).signum() < 0) return null;
            }
            return new ArrayList<>(best.values());
        }

        /** The equalities that pairs of opposite inequalities pin down, among those that can be solved for a variable. */
        private List<Linear> equalitiesAmong(List<Linear> ineqs) {
            Map<Map<Integer, BigInteger>, Linear> by = new HashMap<>();
            for (Linear t : ineqs) by.put(t.coefficients(), t);
            List<Linear> out = new ArrayList<>();
            for (Linear t : ineqs) {
                Linear opposite = by.get(t.negate().coefficients());
                if (opposite != null && t.constant().add(opposite.constant()).signum() == 0 && unitVariable(t) >= 0
                    && t.toString().compareTo(opposite.toString()) < 0) {
                    out.add(t);
                }
            }
            return out;
        }

        /** The variable to eliminate next: the one whose elimination makes the fewest new constraints; -1 for none. */
        private int pickVariable(List<Linear> ineqs) {
            Map<Integer, int[]> counts = new TreeMap<>();
            for (Linear t : ineqs) {
                for (Map.Entry<Integer, BigInteger> c : t.coefficients().entrySet()) {
                    if (c.getKey() == keep) continue;
                    int[] pn = counts.computeIfAbsent(c.getKey(), k -> new int[2]);
                    pn[c.getValue().signum() > 0 ? 0 : 1]++;
                }
            }
            int best = -1;
            long bestCost = Long.MAX_VALUE;
            for (Map.Entry<Integer, int[]> e : counts.entrySet()) {
                long p = e.getValue()[0];
                long n = e.getValue()[1];
                long cost = p * n - p - n;
                if (cost < bestCost) {
                    bestCost = cost;
                    best = e.getKey();
                }
            }
            return best;
        }

        private List<Linear> eliminate(int v, List<Linear> ineqs) {
            List<Linear> pos = new ArrayList<>();
            List<Linear> neg = new ArrayList<>();
            List<Linear> out = new ArrayList<>();
            for (Linear t : ineqs) {
                int s = t.coef(v).signum();
                (s > 0 ? pos : s < 0 ? neg : out).add(t);
            }
            List<Linear> held = new ArrayList<>(pos);
            held.addAll(neg);
            stages.add(Map.entry(v, held));
            spend(pos.size() * neg.size() + 1);
            for (Linear p : pos) {
                BigInteger a = p.coef(v);
                for (Linear n : neg) {
                    BigInteger b = n.coef(v).negate();
                    out.add(p.times(b).plus(n.times(a)));
                }
            }
            out = tighten(out);
            if (out != null && out.size() > MAX_ROWS) throw new Exhausted();
            return out;
        }

        /** A model by back substitution, checked against every atom; unknown where no integer fits a variable. */
        private Sat model() {
            Map<Integer, BigInteger> m = new HashMap<>();
            for (int i = stages.size() - 1; i >= 0; i--) {
                int v = stages.get(i).getKey();
                BigInteger lo = null;
                BigInteger hi = null;
                for (Linear c : stages.get(i).getValue()) {
                    BigInteger a = c.coef(v);
                    BigInteger r = c.substitute(v, Linear.ZERO).eval(m);
                    // a*v + r >= 0
                    if (a.signum() > 0) {
                        BigInteger l = Linear.ceilDiv(r.negate(), a);
                        lo = lo == null ? l : lo.max(l);
                    } else {
                        BigInteger h = Linear.floorDiv(r, a.negate());
                        hi = hi == null ? h : hi.min(h);
                    }
                }
                if (lo != null && hi != null && lo.compareTo(hi) > 0) return Sat.UNKNOWN;
                BigInteger value = BigInteger.ZERO;
                if (lo != null && lo.signum() > 0) value = lo;
                else if (hi != null && hi.signum() < 0) value = hi;
                m.put(v, value);
            }
            for (Map.Entry<Integer, Linear> d : defs.entrySet()) m.put(d.getKey(), d.getValue().eval(m));
            for (Formula.Atom a : atoms) if (!a.holds(m)) return Sat.UNKNOWN;
            return new Sat(Sat.Kind.SAT, m);
        }
    }
}
