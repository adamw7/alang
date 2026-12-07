package alang.it;

import static org.junit.jupiter.api.Assertions.*;

import alang.Harness;
import alang.util.Json;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

/**
 * The loop AGENTS.md teaches, one command after another through the packaged jar, on a program written the way a
 * model first writes one: `check` reports, `fix` and `fmt` rewrite the file, `test` passes, `fuzz` finds the input
 * the tests missed, a contract rules it out, and the tool is then called, debugged and compiled to C. Each step
 * reads the file the step before it wrote, which no single in-process test does.
 */
@Timeout(180)
class WorkflowIntegrationTest {
    @TempDir
    Path dir;

    /** Habits from other languages: `&&`, a missing `;`, a `var` without a type, and a layout of its own. */
    private static final String FIRST_DRAFT = """
        /// The mean of the first n scores, rounded toward zero.
        tool fn average(scores: list[i32; 8], n: i64) -> i64
            requires n >= 0 && n <= len(scores)
        {
            var total = 0;
            for i in 0..n {
                total += i64(scores[i])
            }
            return total / n;
        }

        fn main() {
            print( average([3, 4, 8], 3) );
        }

        test "the mean of three scores" {
            assert average([3, 4, 8], 3) == 5;
        }
        """;

    @Test
    void fromAFirstDraftToAToolAndAProgramInC() {
        Path program = Alang.write(dir, "average.al", FIRST_DRAFT);

        // 1. check: the first diagnostic says what to write instead, and carries the edit that does it.
        Alang.Result checked = Alang.run(dir, "check", "average.al", "--json");
        assertEquals(1, checked.code(), checked::toString);
        Map<?, ?> first = (Map<?, ?>) ((List<?>) checked.object().get("diagnostics")).get(0);
        assertEquals("E0001", first.get("code"), checked::toString);
        assertEquals(3, Alang.num(first.get("line")), checked::toString);
        assertTrue(((String) first.get("hint")).contains("`and`"), checked::toString);
        assertNotNull(first.get("fix"), checked::toString);

        // fix applies every mechanical fix, round by round, until the file checks.
        Alang.Result fixed = Alang.run(dir, "fix", "average.al", "--write");
        assertEquals(0, fixed.code(), fixed::toString);
        assertTrue(fixed.out().contains("wrote average.al: 3 fix(es)"), fixed::toString);
        String source = Alang.read(dir, "average.al");
        assertTrue(source.contains("    requires n >= 0 and n <= len(scores)\n"), source);
        assertTrue(source.contains("    var total: i64 = 0;\n"), source);
        assertTrue(source.contains("        total += i64(scores[i]);\n"), source);
        Alang.Result clean = Alang.run(dir, "check", "average.al", "--json");
        assertEquals(0, clean.code(), clean::toString);
        assertEquals(List.of(), clean.object().get("diagnostics"), clean::toString);

        // fmt: the one layout.
        assertNotEquals(0, Alang.run(dir, "fmt", "average.al", "--check").code(), "the draft's layout passed fmt --check");
        Alang.Result formatted = Alang.run(dir, "fmt", "average.al", "--write");
        assertEquals(0, formatted.code(), formatted::toString);
        assertTrue(Alang.read(dir, "average.al").contains("    print(average([3, 4, 8], 3));\n"), () -> Alang.read(dir, "average.al"));
        Alang.Result laidOut = Alang.run(dir, "fmt", "average.al", "--check");
        assertEquals(0, laidOut.code(), laidOut::toString);

        // 2. test: the one test passes.
        Alang.Result tested = Alang.run(dir, "test", "average.al", "--json");
        assertEquals(0, tested.code(), tested::toString);
        assertEquals(1, Alang.num(tested.object().get("passed")), tested::toString);

        // 3. fuzz: the input the test did not try, with the arguments that hit it.
        Alang.Result fuzzed = Alang.run(dir, "fuzz", "average.al", "--json");
        assertEquals(1, fuzzed.code(), fuzzed::toString);
        List<?> traps = (List<?>) ((Map<?, ?>) ((List<?>) fuzzed.object().get("entries")).get(0)).get("traps");
        assertEquals(1, traps.size(), fuzzed::toString);
        Map<?, ?> trap = (Map<?, ?>) traps.get(0);
        assertEquals("R0002", trap.get("code"), fuzzed::toString);
        assertEquals(0, Alang.num(((Map<?, ?>) trap.get("arguments")).get("n")), fuzzed::toString);

        // The contract rules that input out, and the fuzzer then finds nothing.
        Alang.write(dir, "average.al", Alang.read(dir, "average.al").replace("requires n >= 0 and", "requires n > 0 and"));
        Alang.Result robust = Alang.run(dir, "fuzz", "average.al");
        assertEquals(0, robust.code(), robust::toString);
        assertTrue(robust.out().contains("fuzz: no traps"), robust::toString);

        // The tool, as a host calls it; a call that breaks the contract traps instead of dividing by zero.
        assertEquals(new Alang.Result(0, "{\"ok\": true, \"result\": 5, \"stdout\": \"\", \"steps\": 9}\n", ""),
            Alang.run(dir, "call", "average.al", "average", "{\"scores\": [3, 4, 8], \"n\": 3}"));
        Alang.Result refused = Alang.run(dir, "call", "average.al", "average", "{\"scores\": [3], \"n\": 0}");
        assertEquals(1, refused.code(), refused::toString);
        assertEquals("R0006", ((Map<?, ?>) refused.object().get("error")).get("code"), refused::toString);

        // 4. run, then the same program compiled to C prints the same bytes.
        Alang.Result ran = Alang.run(dir, "run", "average.al");
        assertEquals(new Alang.Result(0, "5\n", ""), ran);
        Alang.Result built = Alang.run(dir, "build", "average.al", "-o", "average.c");
        assertEquals(0, built.code(), built::toString);
        assertTrue(Files.isRegularFile(dir.resolve("average.c")), built::toString);
        String cc = Alang.available("cc", "--version") ? "cc" : Alang.available("gcc", "--version") ? "gcc" : null;
        Assumptions.assumeTrue(cc != null, "no C compiler (cc or gcc) to compile the C");
        Path binary = dir.resolve("average.exe");
        Alang.Result compiled = exec(dir, cc, "-std=c99", "-O2", "average.c", "-lm", "-o", binary.toString());
        assertEquals(0, compiled.code(), compiled::toString);
        assertEquals(ran.out(), exec(dir, binary.toString()).out(), program::toString);
    }

    @Test
    void debugStopsAtABreakpointAndShowsTheVariables() {
        Path examples = Harness.ROOT.resolve("examples");
        Alang.Result r = Alang.runWithInput(examples, "run\nlocals\ncontinue\n", "debug", "fizzbuzz.al", "--break", "5", "--json",
            "--max-stops", "0");
        assertEquals(0, r.code(), r::toString);
        List<Map<?, ?>> events = r.out().lines().<Map<?, ?>>map(l -> (Map<?, ?>) Json.parse(l)).toList();
        List<?> kinds = events.stream().map(e -> e.get("event")).toList();
        assertEquals(List.of("breakpoint", "stopped", "variables", "output", "stopped", "output", "stops_exhausted", "output",
            "exited"), kinds, r::toString);
        Map<?, ?> stop = events.get(1);
        assertEquals(5, Alang.num(stop.get("line")), r::toString);
        assertEquals("fn fizzbuzz", stop.get("function"), r::toString);
        assertEquals("[{\"name\": \"n\", \"type\": \"i64\", \"value\": \"1\"}, "
                + "{\"name\": \"out\", \"type\": \"str[16]\", \"value\": \"\\\"\\\"\"}]",
            Alang.text(events.get(2).get("variables")), r::toString);
        assertEquals(true, events.getLast().get("ok"), r::toString);
    }

    @Test
    void aVendoredPackageIsPinnedThenGuarded() {
        Alang.write(dir, "vendor/text/alang.json", "{\"name\": \"text\", \"version\": \"1.0.0\"}\n");
        Alang.write(dir, "vendor/text/fmt.al", "fn shout(s: str[32]) -> str[32] {\n    return to_upper(s);\n}\n");
        Alang.write(dir, "alang.json", "{\"name\": \"app\", \"dependencies\": {\"text\": {\"path\": \"vendor/text\"}}}\n");
        Alang.write(dir, "app.al", "import \"@text/fmt.al\" as text;\n\nfn main() {\n    print(text.shout(\"hi\"));\n}\n");

        Alang.Result unpinned = Alang.run(dir, "check", "app.al");
        assertEquals(1, unpinned.code(), unpinned::toString);
        assertTrue(unpinned.err().contains("error[E0706]"), unpinned::toString);

        Alang.Result locked = Alang.run(dir, "deps", "app.al", "--lock");
        assertEquals(0, locked.code(), locked::toString);
        assertTrue(Pattern.compile("\"sha256\": \"[0-9a-f]{64}\"").matcher(Alang.read(dir, "alang.json")).find(),
            () -> Alang.read(dir, "alang.json"));
        assertEquals(new Alang.Result(0, "HI\n", ""), Alang.run(dir, "run", "app.al"));

        // An edit to the package is refused until it is locked again.
        Alang.write(dir, "vendor/text/fmt.al", "fn shout(s: str[32]) -> str[32] {\n    return to_lower(s);\n}\n");
        Alang.Result changed = Alang.run(dir, "run", "app.al");
        assertEquals(1, changed.code(), changed::toString);
        assertTrue(changed.err().contains("error[E0706]"), changed::toString);
        assertEquals(0, Alang.run(dir, "deps", "app.al", "--lock").code());
        assertEquals(new Alang.Result(0, "hi\n", ""), Alang.run(dir, "run", "app.al"));
    }

    /** Runs a program other than alang, in {@code dir}. */
    private static Alang.Result exec(Path dir, String... command) {
        try {
            return Alang.exec(new ProcessBuilder(command).directory(dir.toFile()), new byte[0]);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
