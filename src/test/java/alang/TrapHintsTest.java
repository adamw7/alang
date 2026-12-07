package alang;

import static org.junit.jupiter.api.Assertions.*;

import alang.check.Checker;
import alang.cli.Frontend;
import alang.diag.Code;
import alang.diag.Source;
import alang.interp.Trap;
import org.junit.jupiter.api.*;

/**
 * A trap that one fix answers has a hint of its own, naming what the program called the value; the others keep
 * their code's explanation.
 */
class TrapHintsTest {
    private static Trap trap(String body) {
        Frontend.Result r = Frontend.compile(new Source("t.al", "fn main() {\n" + body + "\n}\n"), Checker.DEFAULT_MAX_STACK);
        assertTrue(r.ok(), () -> r.diags().renderText());
        Trap t = Harness.runMain(r).trap();
        assertNotNull(t, "no trap");
        return t;
    }

    private static void hint(String body, Code code, String... parts) {
        Trap t = trap(body);
        assertEquals(code, t.code, t::getMessage);
        for (String p : parts) assertTrue(t.hint().contains(p), () -> "\"" + p + "\" not in the hint: " + t.hint());
        assertNotEquals(code.explanation, t.hint());
    }

    @Test
    void pushToAFullListNamesTheList() {
        hint("var seen: list[i64; 1] = [1];\npush(mut seen, 2);", Code.R0004, "len(seen) < cap(seen)");
    }

    @Test
    void appendNamesTheStr() {
        hint("var out: str[2] = \"\";\nappend(mut out, \"abc\");", Code.R0004, "len(out) + len(text) <= cap(out)");
    }

    @Test
    void fullMapAndSet() {
        hint("var m: map[i64, i64; 1] = [];\nm[1] = 1;\nm[2] = 2;", Code.R0004, "contains(m, k) or len(m) < cap(m)");
        hint("var s: set[i64; 1] = [];\ninsert(mut s, 1);\ninsert(mut s, 2);", Code.R0004, "contains(s, x)");
    }

    @Test
    void missingKey() {
        hint("let m: map[i64, i64; 2] = [];\nprint(m[3]);", Code.R0003, "get_or(m, k, default)");
    }

    @Test
    void indexNamesTheIndexAndTheList() {
        hint("let xs: list[i64; 4] = [1];\nlet k: i64 = 0;\nprint(xs[k + 1]);", Code.R0003, "0 <= (k + 1) and (k + 1) < len(xs)");
    }

    @Test
    void aCallOrIndexIsNotParenthesized() {
        hint("let xs: list[i64; 4] = [];\nprint(10 / len(xs));", Code.R0002, "check `len(xs) != 0` first",
            "`requires len(xs) != 0`");
        hint("let xs: list[i64; 4] = [0];\nprint(10 / xs[0]);", Code.R0002, "check `xs[0] != 0` first");
        hint("let xs: list[i64; 4] = [0];\nprint(10 / (xs[0] + 0));", Code.R0002, "check `(xs[0] + 0) != 0` first");
    }

    @Test
    void overflowNamesTheCheckedBuiltin() {
        hint("let a: i64 = i64.MAX;\nprint(a + 1);", Code.R0001, "checked_add");
        hint("let a: i64 = i64.MIN;\nprint(a - 1);", Code.R0001, "checked_sub");
        hint("let a: i64 = i64.MAX;\nprint(a * 2);", Code.R0001, "checked_mul");
        hint("let a: i64 = i64.MIN;\nprint(abs(a));", Code.R0001, "i64.MIN");
    }

    @Test
    void negationIsNotSubtraction() {
        // `-x` overflows only at the minimum: the hint names that, not checked_sub(a, b) as `a - b` would.
        Trap t = trap("let x: i8 = -128;\nprint(-x);");
        assertEquals("integer overflow: result of `-` does not fit in i8", t.getMessage());
        assertTrue(t.hint().startsWith("-i8.MIN has no i8 value: check `x != i8.MIN` first"), t.hint());
        assertFalse(t.hint().contains("subtracting"), t.hint());
        hint("let x: i64 = i64.MIN;\nprint(-x);", Code.R0001, "-i64.MIN has no i64 value");
    }

    @Test
    void divisionNamesTheDivisor() {
        hint("let d: i64 = 0;\nprint(10 / d);", Code.R0002, "`d != 0`", "requires d != 0");
        hint("var x: i64 = 10;\nlet d: i64 = 0;\nx %= d;\nprint(x);", Code.R0002, "`d != 0`");
    }

    @Test
    void narrowingAndNumberText() {
        hint("let line: str[16] = \"abcdefgh\";\nprint(str[4](line));", Code.R0004,
            "len(line) <= 4", "str[4](line[0..min(len(line), 4)])");
        hint("print(str[4](12345));", Code.R0004, "str[24]");
    }

    @Test
    void splitPointsToTrySplit() {
        hint("let s: str[16] = \"a,b,c\";\nlet p: list[str[4]; 2] = split(s, \",\");\nprint(p);", Code.R0004, "try_split");
    }

    @Test
    void loopLimitAndEmptyPop() {
        hint("var i: i64 = 0;\nwhile i < 10 limit 3 {\n    i += 1;\n}", Code.R0008, "raise the limit");
        hint("var stack: list[i64; 2] = [];\nlet x: i64 = pop(mut stack);\nprint(x);", Code.R0012, "len(stack) > 0");
    }

    @Test
    void otherTrapsKeepTheExplanation() {
        Trap t = trap("panic(\"stop\");");
        assertEquals(Code.R0010, t.code);
        assertEquals(Code.R0010.explanation, t.hint());
    }
}
