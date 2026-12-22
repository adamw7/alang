package alang.check;

import static org.junit.jupiter.api.Assertions.*;

import alang.Harness;
import alang.ast.Ast.*;
import alang.cli.Frontend;
import alang.diag.Source;
import alang.interp.Interpreter;
import alang.interp.Trap;
import java.io.ByteArrayOutputStream;
import java.util.*;
import java.util.stream.Stream;
import org.junit.jupiter.api.*;

/**
 * The step bound (StepBound): the checker finds the most steps a call can cost before it is made, from loop limits,
 * ranges that `requires` and the arguments of calls bound, and capacities; a loop that nothing bounds leaves its
 * routine without one, and says why. Each program's main below costs at most its bound: the interpreter checks every
 * call against its own bound while the tests run (alang.auditSteps), and these programs drive the builtins whose
 * work grows fastest to their worst cases.
 */
class StepBoundTest {
    private static StepBound bound(String code) {
        Frontend.Result r = Frontend.compile(new Source("t.al", code), Checker.DEFAULT_MAX_STACK);
        assertTrue(r.ok(), () -> r.diags().renderText());
        return r.check().steps();
    }

    private static StepBound.Entry entry(StepBound b, String label) {
        return b.routines.stream().filter(e -> e.label().equals(label)).findFirst().orElseThrow();
    }

    @Test
    void requiresBoundsALoopOverAParameter() {
        String code = """
            tool fn total(n: i64) -> i64
                requires n >= 0 and n <= LIMIT
            {
                var t: i64 = 0;
                for i in 0..n {
                    t += i;
                }
                return t;
            }
            """;
        StepBound.Entry small = entry(bound(code.replace("LIMIT", "100")), "fn total");
        StepBound.Entry large = entry(bound(code.replace("LIMIT", "10000")), "fn total");
        assertTrue(small.bounded() && large.bounded());
        // A statement and an iteration of the loop are a step each: about two steps an iteration, and a few more.
        assertTrue(small.maxSteps() >= 200 && small.maxSteps() < 1000, () -> "bound " + small.maxSteps());
        assertTrue(large.maxSteps() >= 100 * small.maxSteps() / 2, () -> "bounds " + small.maxSteps() + ", " + large.maxSteps());
    }

    @Test
    void anUnboundedLoopSaysWhereAndWhy() {
        StepBound b = bound("""
            tool fn total(n: i64) -> i64 {
                var t: i64 = 0;
                for i in 0..n {
                    t += i;
                }
                return t;
            }

            tool fn twice(n: i64) -> i64 {
                return total(n) * 2;
            }
            """);
        StepBound.Entry total = entry(b, "fn total");
        assertFalse(total.bounded());
        assertEquals(-1, total.maxSteps());
        assertEquals(3, total.why().span().line());
        assertTrue(b.explain(total.why()).contains("for loop at line 3 runs up to `n`"), () -> b.explain(total.why()));
        // A caller is unbounded through it, and is told which function.
        StepBound.Entry twice = entry(b, "fn twice");
        assertFalse(twice.bounded());
        assertTrue(b.explain(twice.why()).endsWith("(through `total`)"), () -> b.explain(twice.why()));
        assertEquals(-1, b.maxSteps());
    }

    @Test
    void aCallWithKnownArgumentsBoundsItsCallee() {
        StepBound b = bound("""
            fn total(n: i64) -> i64 {
                var t: i64 = 0;
                for i in 0..n {
                    t += i;
                }
                return t;
            }

            fn main() {
                let k: i64 = 40;
                print(total(k) + total(k * 2));
            }
            """);
        assertFalse(entry(b, "fn total").bounded());
        StepBound.Entry main = entry(b, "fn main");
        assertTrue(main.bounded(), () -> b.explain(main.why()));
        assertTrue(main.maxSteps() >= 240 && main.maxSteps() < 2000, () -> "bound " + main.maxSteps());
    }

    @Test
    void loopsOverCollectionsAndWhileLimitsAreBounded() {
        StepBound b = bound("""
            fn tally(xs: list[str[16]; 32], s: str[64]) -> i64 {
                var n: i64 = 0;
                for x in xs {
                    n += len(x);
                }
                for w in words(s) {
                    n += len(w);
                }
                var i: i64 = 0;
                while i < n limit 64 {
                    i += 1;
                }
                let m: i64 = len(xs);
                for j in 0..m {
                    n += j;
                }
                return n;
            }

            fn spin(k: u8) -> i64 {
                var i: i64 = 0;
                while i < 1000 limit k {
                    i += 1;
                }
                return i;
            }

            fn forever(k: i64) -> i64 {
                var i: i64 = 0;
                while i < 1000000 limit k {
                    i += 1;
                }
                return i;
            }
            """);
        assertTrue(entry(b, "fn tally").bounded());
        // A u8 limit is at most 255.
        StepBound.Entry spin = entry(b, "fn spin");
        assertTrue(spin.bounded() && spin.maxSteps() >= 2 * 255, () -> "bound " + spin.maxSteps());
        StepBound.Entry forever = entry(b, "fn forever");
        assertFalse(forever.bounded());
        assertTrue(b.explain(forever.why()).contains("while loop at line 30 runs up to `k` times"), () -> b.explain(forever.why()));
    }

    @Test
    void lengthsBoundedByRequiresBoundTheirLoops() {
        String code = """
            tool fn total(xs: list[i64; 1000]) -> i64
                REQUIRES
            {
                var t: i64 = 0;
                for x in xs {
                    t += x;
                }
                return t;
            }
            """;
        long whole = entry(bound(code.replace("REQUIRES", "requires true")), "fn total").maxSteps();
        long few = entry(bound(code.replace("REQUIRES", "requires len(xs) <= 10")), "fn total").maxSteps();
        assertTrue(few < whole / 10, () -> few + " vs " + whole);
    }

    /** `requires len(xs) <= 1` holds at the call: a `mut` xs may grow after it. */
    @Test
    void lengthsOfMutParametersAreNotBoundedByRequires() {
        String code = """
            fn grow(xs: mut list[i64; 1000]) -> i64
                REQUIRES
            {
                while len(xs) < 1000 limit 1000 {
                    push(mut xs, 1);
                }
                var t: i64 = 0;
                for x in xs {
                    t += x;
                }
                return t;
            }

            fn main() {
                var xs: list[i64; 1000] = [];
                let t: i64 = grow(mut xs);
                print(t);
            }
            """;
        long whole = entry(bound(code.replace("REQUIRES", "requires true")), "fn grow").maxSteps();
        long few = entry(bound(code.replace("REQUIRES", "requires len(xs) <= 1")), "fn grow").maxSteps();
        assertTrue(few >= whole, () -> few + " vs " + whole);
    }

    /** Programs whose main drives a builtin to the most work its types allow: each must cost at most its bound. */
    private static final List<String> WORST_CASES = List.of(
        // Text searched for a pattern that almost matches everywhere.
        """
        fn main() {
            var s: str[512] = "";
            for i in 0..511 {
                push(mut s, 'a');
            }
            let p: str[64] = repeat("a", 63);
            let pb: str[65] = f"{p}b";
            let r: str[512] = replace(s, "a", "");
            let parts: list[str[512]; 8] = split(s, "ab");
            print(contains(s, pb), count(s, "aa"), len(r), len(parts));
        }
        """,
        // Sorts, unique and frequencies of distinct elements, in reverse.
        """
        fn main() {
            var xs: list[i64; 300] = [];
            for i in rev 0..300 {
                push(mut xs, i * 7919 % 1009);
            }
            var ys: list[i64; 300] = xs;
            sort(mut ys);
            var zs: list[i64; 300] = xs;
            unique(mut zs);
            let f: map[i64, i64; 300] = frequencies(xs);
            var ws: list[i64; 300] = xs;
            sort_by(mut ws, fn(a: i64, b: i64) -> bool => a > b);
            print(ys[0], len(zs), len(f), ws[0], median(xs));
        }
        """,
        // Regular expressions, edit distance and globs over long text.
        """
        fn main() {
            let s: str[200] = repeat("ab", 100);
            let t: str[200] = repeat("ba", 100);
            let r: str[512] = re_replace(s, r"a", "xyz");
            let parts: list[str[200]; 128] = re_split(s, r"b");
            print(re_match(s, r"(a|b)*c"), re_find(s, r"(?=b)b+"), len(r));
            print(len(parts), edit_distance(s, t), glob_match(s, "*a*b*a*c"));
        }
        """,
        // Text written out: floats, nested collections, JSON.
        """
        fn main() {
            var xs: list[f64; 50] = [];
            for i in 0..50 {
                push(mut xs, 1.0 / f64(i + 3) * 1.0e-300);
            }
            print(xs);
            let j: str[4096] = to_json(xs);
            print(len(j));
            let back: Option<list[f64; 50]> = from_json(j);
            print(is_some(back));
        }
        """);

    @TestFactory
    Stream<DynamicTest> worstCasesCostAtMostTheirBound() {
        List<DynamicTest> tests = new ArrayList<>();
        int n = 0;
        for (String code : WORST_CASES) {
            tests.add(Harness.dynamicTest("worst case " + ++n, () -> {
                Frontend.Result r = Frontend.compile(new Source("w.al", code), Checker.DEFAULT_MAX_STACK);
                assertTrue(r.ok(), () -> r.diags().renderText());
                FnDecl main = r.program().function("main");
                StepBound.Entry e = r.check().steps().of(main);
                assertTrue(e.bounded(), () -> r.check().steps().explain(e.why()));
                Interpreter in = new Interpreter(r.diags().source(), new ByteArrayOutputStream(), 0);
                try {
                    in.runMain(main, new byte[0]);
                } catch (Trap t) {
                    fail(t.getMessage());
                }
                assertTrue(in.steps() <= e.maxSteps(), () -> in.steps() + " steps, bound " + e.maxSteps());
            }));
        }
        return tests.stream();
    }
}
