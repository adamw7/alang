package alang.check;

import static org.junit.jupiter.api.Assertions.*;

import alang.Harness;
import alang.cli.Frontend;
import alang.diag.Code;
import alang.diag.Diagnostic;
import alang.diag.Source;
import alang.interp.Trap;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.*;

/**
 * E0901 is sound: each program below is rejected, and when it is run all the same (its AST is fully checked), the
 * first trap it meets is one the checker reported, with that code, where it said: where the trap is, or at a call
 * that leads to it. The same holds for the programs of tests/errors that expect E0901. tests/run/sure_traps_none.al
 * holds the code that must not be reported.
 */
class SureTrapsTest {
    private static final Pattern TRAP_CODE = Pattern.compile("\\((R\\d{4})\\)");
    /** A call in a trap's trace: "fn front (called at 6:11)". */
    private static final Pattern CALLED_AT = Pattern.compile("\\(called at (\\d+:\\d+)\\)");

    /** Each program's main meets the trap that the checker must report. */
    private static final List<String> PROGRAMS = List.of(
        // Evaluated: literals, constants, `let` and `var` values.
        "fn main() {\n    let x: u8 = 200 + 100;\n    print(x);\n}\n",
        "const BIG: i64 = 9223372036854775807;\nfn main() {\n    print(BIG + 1);\n}\n",
        "fn main() {\n    let n: i8 = -128;\n    print(-n);\n}\n",
        "fn main() {\n    let zero: i64 = 0;\n    print(10 % zero);\n}\n",
        "fn main() {\n    let a: [i64; 3] = [1, 2, 3];\n    let i: i64 = 1 + 2;\n    print(a[i]);\n}\n",
        "fn main() {\n    let s: str[8] = \"abc\";\n    print(s[-1]);\n}\n",
        "fn main() {\n    print(u8(i64(300)));\n}\n",
        "fn main() {\n    print(i32(1.0e20));\n}\n",
        "fn main() {\n    print(f64(\"1,5\"));\n}\n",
        "fn main() {\n    print(str[3](\"abcd\"));\n}\n",
        "fn main() {\n    let xs: list[i64; 4] = [];\n    print(min(xs));\n}\n",
        "fn main() {\n    print(clamp(5, 10, 0));\n}\n",
        "fn main() {\n    print(isqrt(-4));\n}\n",
        "fn main() {\n    print(format_time(90000));\n}\n",
        "fn main() {\n    print(slice(\"abc\", 2, 9));\n}\n",
        "fn main() {\n    print(1 << 64);\n}\n",
        "fn main() {\n    assert 1 + 1 == 3;\n}\n",
        "fn main() {\n    let a: [i64; 2] = [1, 2];\n    assert_eq(a, [1, 3]);\n}\n",
        // Followed through straight-line code.
        "fn main() {\n    var s: str[4] = \"abc\";\n    append(mut s, \"de\");\n    print(s);\n}\n",
        "fn main() {\n    var xs: list[i64; 2] = [1];\n    let a: i64 = pop(mut xs);\n    let b: i64 = pop(mut xs);\n    print(a, b);\n}\n",
        "fn main() {\n    var n: u8 = 250;\n    n += 3;\n    n += 3;\n    print(n);\n}\n",
        "fn main() {\n    var xs: list[i64; 2] = [];\n    push(mut xs, 1);\n    push(mut xs, 2);\n    push(mut xs, 3);\n}\n",
        "fn main() {\n    var m: map[i64, i64; 1] = [];\n    m[1] = 1;\n    print(m[2]);\n}\n",
        "fn main() {\n    var i: i64 = 0;\n    i = 5;\n    let a: [i64; 5] = [0; 5];\n    print(a[i]);\n}\n",
        "fn main() {\n    var d: i64 = 3;\n    if true {\n        d = 0;\n    }\n    print(1 / d);\n}\n",
        "fn main() {\n    let z: i64 = 0;\n    match z {\n        1 => { print(1); }\n        0 => { print(1 / z); }\n        _ => { print(2); }\n    }\n}\n",
        "fn f(n: i64) -> i64 {\n    let z: i64 = 0;\n    return match z { 1 => n, _ => n / z };\n}\nfn main() {\n    print(f(3));\n}\n",
        // `?` on a value known to be Option.Some goes on.
        "fn some(n: i64) -> Option<i64> {\n    return Option.Some(n);\n}\nfn f(n: i64) -> Option<i64> {\n    some(1)?;\n    let z: i64 = 0;\n    return Option.Some(n / z);\n}\nfn main() {\n    print(f(3));\n}\n",
        // Whatever the other operands are.
        "fn f(x: i64) -> i64 {\n    return x / 0;\n}\nfn main() {\n    print(f(3));\n}\n",
        "fn f(x: i64) -> i64 {\n    var y: i64 = x;\n    y %= 0;\n    return y;\n}\nfn main() {\n    print(f(3));\n}\n",
        "fn f(x: u32) -> u32 {\n    return x >> 32;\n}\nfn main() {\n    print(f(3));\n}\n",
        "fn f(xs: list[i64; 4]) -> i64 {\n    return xs[4];\n}\nfn main() {\n    print(f([1, 2, 3, 4]));\n}\n",
        "fn f(xs: [i64; 3], i: i64) -> i64 {\n    return xs[3] + i;\n}\nfn main() {\n    print(f([1, 2, 3], 0));\n}\n",
        "fn f(s: str[8]) -> str[8] {\n    return s[2..9];\n}\nfn main() {\n    print(f(\"abc\"));\n}\n",
        "fn f(x: i64) -> i64 {\n    return pow(x, -1);\n}\nfn main() {\n    print(f(2));\n}\n",
        "fn f(s: str[8]) -> i64 {\n    return count(s, \"\");\n}\nfn main() {\n    print(f(\"abc\"));\n}\n",
        "fn f(s: str[8]) -> str[16] {\n    return replace(s, \"\", \"x\");\n}\nfn main() {\n    print(f(\"abc\"));\n}\n",
        "fn f(s: str[8]) -> Option<(str[8], str[8])> {\n    return split_once(s, \"\");\n}\nfn main() {\n    print(f(\"abc\"));\n}\n",
        "fn f(x: i64) -> str[64] {\n    return to_base(x, 1);\n}\nfn main() {\n    print(f(2));\n}\n",
        "fn f(s: str[8]) -> Option<i64> {\n    return parse_i64(s, 40);\n}\nfn main() {\n    print(f(\"1\"));\n}\n",
        "fn f(x: f64) -> str[32] {\n    return fixed(x, 21);\n}\nfn main() {\n    print(f(1.5));\n}\n",
        "fn f(x: f64) -> f64 {\n    return round(x, -1);\n}\nfn main() {\n    print(f(1.5));\n}\n",
        "fn f(s: str[8]) -> str[16] {\n    return repeat(s, -1);\n}\nfn main() {\n    print(f(\"a\"));\n}\n",
        "fn f(x: i64) -> str[16] {\n    return pad_left(x, 2000000, ' ');\n}\nfn main() {\n    print(f(1));\n}\n",
        "fn f(y: i64) -> i64 {\n    return days_in_month(y, 0);\n}\nfn main() {\n    print(f(2026));\n}\n",
        "fn f(a: i64) -> i64 {\n    return mul_mod(a, a, -5);\n}\nfn main() {\n    print(f(2));\n}\n",
        "fn f(a: i64) -> i64 {\n    return pow_mod(a, -1, 7);\n}\nfn main() {\n    print(f(2));\n}\n",
        "fn f(a: i64) -> i64 {\n    return rem_euclid(a, 0);\n}\nfn main() {\n    print(f(2));\n}\n",
        "fn f(xs: list[i64; 4]) -> f64 {\n    return percentile(xs, -1.0);\n}\nfn main() {\n    print(f([1]));\n}\n",
        "fn f(n: i64) -> str[24] {\n    return format_decimal(n, 19);\n}\nfn main() {\n    print(f(1));\n}\n",
        "fn f(s: str[8]) -> Option<i64> {\n    return parse_decimal(s, -1);\n}\nfn main() {\n    print(f(\"1\"));\n}\n",
        "fn f(s: str[8]) -> str[8] {\n    var t: str[8] = s;\n    push_char(mut t, 55296);\n    return t;\n}\nfn main() {\n    print(f(\"a\"));\n}\n",
        "fn f(s: str[16]) -> str[16] {\n    return truncate(s, 1, \"...\");\n}\nfn main() {\n    print(f(\"abcdef\"));\n}\n",
        "fn f(s: str[8]) -> str[2] {\n    var t: str[2] = \"\";\n    append(mut t, s, \"abc\");\n    return t;\n}\nfn main() {\n    print(f(\"\"));\n}\n",
        "fn f(xs: list[i64; 4]) -> i64 {\n    var n: i64 = 0;\n    for w in windows(xs, 0) {\n        n += len(w);\n    }\n    return n;\n}\n"
            + "fn main() {\n    print(f([1, 2]));\n}\n",
        "fn f(s: str[16]) -> i64 {\n    var n: i64 = 0;\n    for p in split(s, \"\") {\n        n += len(p);\n    }\n    return n;\n}\n"
            + "fn main() {\n    print(f(\"a,b\"));\n}\n",
        "const ZERO: i64 = 0;\nfn f(n: i64) -> i64 {\n    var t: i64 = 0;\n    for i in 0..n step ZERO {\n        t += i;\n    }\n    return t;\n}\n"
            + "fn main() {\n    print(f(3));\n}\n",
        "const P: str[4] = \"(ab\";\nfn f(s: str[8]) -> bool {\n    return re_match(s, P);\n}\nfn main() {\n    print(f(\"a\"));\n}\n",
        "const G: str[4] = \"[ab\";\nfn f(s: str[8]) -> bool {\n    return glob_match(s, G);\n}\nfn main() {\n    print(f(\"a\"));\n}\n",
        "const Z: str[8] = \"Mars/Sea\";\nfn f(t: i64) -> str[28] {\n    return format_datetime(t, Z);\n}\nfn main() {\n    print(f(0));\n}\n",
        "fn later(a: i64, b: i64) -> bool {\n    return a > b;\n}\nfn main() {\n    let none: list[i64; 4] = [];\n    print(min_by(none, later));\n}\n",
        // Contracts and host fn limits.
        "fn half(n: i64) -> i64\n    requires n % 2 == 0\n{\n    return n / 2;\n}\nfn main() {\n    print(half(3));\n}\n",
        "fn half(n: i64) -> i64\n    requires n % 2 == 0\n{\n    return n / 2;\n}\nfn main() {\n    let k: i64 = 7;\n    print(half(k));\n}\n",
        "fn positive(n: i64) -> bool {\n    return n > 0;\n}\nfn f(n: i64) -> i64\n    requires positive(n)\n{\n    return n;\n}\nfn main() {\n    print(f(0));\n}\n",
        "fn f(n: i64) -> i64\n    requires 1 > 2\n{\n    return n;\n}\nfn main() {\n    print(f(0));\n}\n",
        "fn f(n: i64) -> i64\n    ensures 1 > 2\n{\n    return n;\n}\nfn main() {\n    print(f(0));\n}\n",
        "host fn pay(cents: i64) -> bool limit sum(cents) <= 100;\nfn main() {\n    print(pay(-101));\n}\n",
        "host fn ping() -> bool limit calls <= 0;\nfn main() {\n    print(ping());\n}\n",
        // Loops that nothing leaves.
        "fn main() {\n    var i: i64 = 0;\n    while true limit 5 {\n        i += 1;\n    }\n    print(i);\n}\n",
        "fn main() {\n    var n: i64 = 0;\n    while let Option.Some(x) = Option.Some(n) limit 3 {\n        n = x + 1;\n    }\n    print(n);\n}\n",
        // Calls of the program's functions with known arguments: the trap inside is reported at the call.
        "fn front(xs: list[i64; 4]) -> i64 {\n    return xs[0];\n}\nfn main() {\n    let none: list[i64; 4] = [];\n    print(front(none));\n}\n",
        "fn bad(x: i32) -> i32\n    ensures result > x\n{\n    return x;\n}\nfn main() {\n    print(bad(1));\n}\n",
        "fn mid(lo: i32, hi: i32) -> i32 {\n    return (lo + hi) / 2;\n}\nfn main() {\n    print(mid(2_000_000_000, 2_100_000_000));\n}\n",
        "fn inner(n: i64) -> i64\n    requires n > 0\n{\n    return n;\n}\nfn outer(n: i64) -> i64 {\n    return inner(n - 5);\n}\n"
            + "fn main() {\n    print(outer(3));\n}\n",
        "fn total(step: i64) -> i64 {\n    var n: i64 = 0;\n    for i in 0..10 step step {\n        n += i;\n    }\n    return n;\n}\n"
            + "fn main() {\n    print(total(3));\n    print(total(0));\n}\n",
        "fn main() {\n    let xs: [i64; 3] = [1, 0, 2];\n    print(count_if(xs, fn(x: i64) -> bool => 10 / x > 1));\n}\n",
        "fn fill_up(xs: mut list[i64; 3], n: i64) {\n    for i in 0..n {\n        push(mut xs, i);\n    }\n}\n"
            + "fn main() {\n    var small: list[i64; 3] = [];\n    fill_up(mut small, 5);\n}\n",
        "fn twice(n: i64) -> i64 {\n    return n * 2;\n}\nfn main() {\n    let k: i64 = twice(3);\n    let a: [i64; 4] = [0; 4];\n    print(a[k]);\n}\n",
        // Whole statements run when all they read is known: loops, branches, matches.
        "fn main() {\n    var t: u8 = 0;\n    for i in 0..30 {\n        t += 10;\n    }\n    print(t);\n}\n",
        "fn main() {\n    var i: i64 = 0;\n    while i < 10 limit 3 {\n        i += 1;\n    }\n    print(i);\n}\n",
        "fn main() {\n    var stock: map[str[8], i64; 4] = [(\"apple\", 3)];\n    for k, v in stock {\n        stock[k] = v + 1;\n    }\n"
            + "    print(stock[\"kiwi\"]);\n}\n",
        "fn main() {\n    var n: i64 = 0;\n    for i in 0..5 {\n        if i % 2 == 0 {\n            n += 1;\n        }\n    }\n"
            + "    let a: [i64; 3] = [1, 2, 3];\n    print(a[n]);\n}\n",
        "enum Mode {\n    Fast,\n    Slow,\n}\nfn main() {\n    let m: Mode = Mode.Slow;\n    var d: i64 = 1;\n    match m {\n"
            + "        Mode.Fast => { d = 2; }\n        Mode.Slow => { d = 0; }\n    }\n    print(10 / d);\n}\n",
        "fn main() {\n    var xs: list[i64; 4] = [3, 1, 2];\n    sort(mut xs);\n    let top: i64 = xs[2];\n    let a: [i64; 3] = [0; 3];\n"
            + "    print(a[top]);\n}\n",
        // Tests: a failing assert on what the program's functions give.
        "fn half(n: i64) -> i64 {\n    return n / 2;\n}\nfn main() {\n    assert half(4) == 3;\n}\n");

    @TestFactory
    Stream<DynamicTest> eachReportedTrapIsTheOneTheRunMeets() {
        List<DynamicTest> tests = new ArrayList<>();
        for (int i = 0; i < PROGRAMS.size(); i++) {
            String program = PROGRAMS.get(i);
            tests.add(Harness.dynamicTest("program " + (i + 1), () -> sound("t.al", program)));
        }
        for (Path p : Harness.files("tests/errors", ".al")) {
            String text = Harness.read(p);
            if (!Harness.name(p).contains("E0901") || !text.contains("fn main(")) continue;
            tests.add(Harness.dynamicTest(Harness.name(p), () -> sound(Harness.name(p), text)));
        }
        return tests.stream();
    }

    /** The program is rejected with E0901, and running it meets one of the traps reported, first. */
    private static void sound(String name, String program) {
        Frontend.Result r = Frontend.compile(new Source(name, program), Checker.DEFAULT_MAX_STACK);
        Set<String> reported = new HashSet<>();
        for (Diagnostic d : r.diags().all()) {
            if (d.code() == Code.E0901) {
                Matcher m = TRAP_CODE.matcher(d.message());
                assertTrue(m.find(), "E0901 without the trap it names: " + d.message());
                reported.add(m.group(1) + " " + d.span().line() + ":" + d.span().col());
            } else {
                assertFalse(d.code().name().startsWith("E"), () -> "an error other than E0901:\n" + r.diags().renderText());
            }
        }
        assertFalse(reported.isEmpty(), () -> "no E0901 for\n" + program + "\n" + r.diags().renderText());
        assertNotNull(r.program(), "no program");
        Harness.Run run = Harness.runMain(r);
        Trap t = run.trap();
        assertNotNull(t, () -> "reported, but the run met no trap:\n" + program);
        // Where the trap is, and each call that led to it.
        List<String> places = new ArrayList<>(List.of(t.code + " " + t.span.line() + ":" + t.span.col()));
        for (String frame : t.trace) {
            Matcher m = CALLED_AT.matcher(frame);
            if (m.find()) places.add(t.code + " " + m.group(1));
        }
        assertTrue(places.stream().anyMatch(reported::contains), () -> "the run met " + places + ": " + t.getMessage()
            + ", but the checker reported " + reported + "\n" + program);
    }

    /** A value too large to evaluate while checking is looked at part by part: what traps in it is still found. */
    @Test
    void largeValuesAreLookedAtByParts() {
        Frontend.Result ok = Frontend.compile(new Source("t.al",
            "fn main() {\n    let big: [u8; 1048576] = [0; 1048576];\n    print(big[1048575]);\n}\n"), Checker.DEFAULT_MAX_STACK);
        assertTrue(ok.diags().all().isEmpty(), () -> ok.diags().renderText());
        assertEquals(null, Harness.runMain(ok).trap());
        sound("t.al", "fn main() {\n    let zero: i64 = 0;\n    let big: [i64; 200000] = [1 / zero; 200000];\n    print(big[0]);\n}\n");
    }

    @Test
    void aTestThatMeansTheTrapIsNoError() {
        String program = "test \"divides by zero\" traps R0002 {\n    let z: i64 = 0;\n    print(1 / z);\n}\n";
        Frontend.Result r = Frontend.compile(new Source("t.al", program), Checker.DEFAULT_MAX_STACK);
        assertTrue(r.diags().all().isEmpty(), () -> r.diags().renderText());
        assertEquals(List.of(), Harness.runTests(r));
    }
}
