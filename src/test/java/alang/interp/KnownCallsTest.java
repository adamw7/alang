package alang.interp;

import static org.junit.jupiter.api.Assertions.*;

import alang.ast.Ast.*;
import alang.check.Checker;
import alang.cli.Frontend;
import alang.diag.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * The calls the checker keeps change nothing but the time it takes: evaluated one after another, with the calls kept and
 * without, the same expressions give the same values and traps, and leave their meters with the same steps and units,
 * whatever the budget.
 */
class KnownCallsTest {
    private static final String PROGRAM = """
        fn work(n: i64) -> i64 {
            var s: i64 = 0;
            for i in 0..n {
                s += i % 7;
            }
            return s;
        }

        fn spread(n: i64) -> [i64; 4] {
            var a: [i64; 4] = [0; 4];
            for i in 0..n {
                a[i % 4] += 1;
            }
            return a;
        }

        fn label(s: str[8], n: i64) -> str[64] {
            var out: str[64] = s;
            for i in 0..n {
                if len(out) < 60 {
                    append(mut out, "x");
                }
            }
            return out;
        }

        fn signed(x: f64, n: i64) -> f64 {
            var s: f64 = x;
            for i in 0..n {
                s *= 2.0;
            }
            return 1.0 / s;
        }

        fn broken(n: i64) -> i64 {
            let zero: i64 = n - n;
            return work(n) / zero;
        }

        fn main() {
            let a: i64 = work(3000);
            let b: i64 = work(3000) + work(3000);
            let c: i64 = work(3000) * 2 + work(2999);
            let d: [i64; 4] = spread(2000);
            let e: i64 = spread(2000)[1] + work(3000);
            let f: str[64] = label("ab", 2000);
            let g: str[64] = label("ab", 2000);
            let h: str[64] = label("ac", 2000);
            let i: f64 = signed(0.0, 2000);
            let j: f64 = signed(-0.0, 2000);
            let k: f64 = signed(0.0, 2000);
            let l: i64 = broken(2000);
            let m: i64 = broken(2000);
            let n: i64 = work(200000);
            let o: i64 = work(200000);
            let p: i64 = work(200000) + 1;
            let q: i64 = work(3000);
            if q > 0 {
                var t: [i64; 4] = spread(2000);
                t[0] = 99;
                var u: str[64] = label("ab", 2000);
                append(mut u, "!");
            }
            let r: i64 = spread(2000)[0];
            let s: str[64] = label("ab", 2000);
        }
        """;

    /** The value of each evaluation, or its trap, with the steps and units its meter has after it. */
    private static List<String> evaluate(List<Stmt> stmts, int slots, long budget, KnownCalls calls) {
        List<String> out = new ArrayList<>();
        Source src = new Source("t.al", PROGRAM);
        for (Stmt st : stmts) {
            Meter m = new Meter(budget);
            String what;
            try {
                if (st instanceof Let l) {
                    Object v = Interpreter.evalKnown(src, l.init, new Object[slots], m, calls);
                    what = new String(Format.toBytes(v, l.init.type), StandardCharsets.UTF_8);
                } else {
                    // What it does with the values calls give back changes those values, not the calls kept.
                    Object[] frame = new Object[slots];
                    frame[((Let) stmts.get(16)).var.slot] = 1L;
                    what = "ran " + Interpreter.runKnown(src, st, frame, m, calls);
                }
            } catch (Trap t) {
                what = "trap " + t.code;
            } catch (Interpreter.InCall c) {
                // Where a budget runs out is not kept, and the checker does not look at it: it reports no such trap.
                what = "trap " + c.trap.code;
            }
            out.add(what + " after " + m.steps() + " steps, " + m.spent() + " units");
        }
        return out;
    }

    @Test
    void takingAKeptCallCostsWhatRunningItDoes() {
        Frontend.Result r = Frontend.compile(new Source("t.al", PROGRAM), Checker.DEFAULT_MAX_STACK);
        // broken(2000) traps on every run, which the checker reports (E0901): every other error is a mistake here.
        assertNotNull(r.program());
        assertTrue(r.diags().all().stream().allMatch(d -> d.code() == Code.E0901 || !d.code().name().startsWith("E")),
            () -> r.diags().renderText());
        FnDecl main = r.program().function("main");
        List<Stmt> stmts = main.body.stmts();
        int slots = main.locals.size();
        int taken = 0;
        // Budgets that end the calls at different points, the room each leaves, and none at all.
        for (long budget : new long[] {0, 1, 50, 2500, 3000, 3500, 6000, 9000, 12_000, 100_000, 1_000_000}) {
            List<String> plain = evaluate(stmts, slots, budget, null);
            KnownCalls calls = new KnownCalls();
            assertEquals(plain, evaluate(stmts, slots, budget, calls), "budget " + budget);
            taken += calls.taken;
        }
        assertTrue(taken > 50, "only " + taken + " calls were taken");
        // The kept value is a copy: the str a call gives back is its own, and -0.0 is not 0.0.
        List<String> plain = evaluate(stmts, slots, 100_000, null);
        assertTrue(plain.get(5).startsWith("\"abxx"), plain.get(5));
        assertTrue(plain.get(7).startsWith("\"acxx"), plain.get(7));
        assertTrue(plain.get(8).startsWith("inf "), plain.get(8));
        assertTrue(plain.get(9).startsWith("-inf "), plain.get(9));
        assertTrue(plain.get(11).startsWith("trap R0002"), plain.get(11));
        assertTrue(plain.get(17).startsWith("ran true"), plain.get(17));
        assertTrue(plain.get(18).startsWith("500 "), plain.get(18));
        assertEquals(plain.get(5).replace("\"", ""), plain.get(19).replace("\"", ""));
        assertTrue(plain.get(13).startsWith("trap R0011"), plain.get(13));
    }
}
