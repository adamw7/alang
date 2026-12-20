package alang;

import static org.junit.jupiter.api.Assertions.*;

import alang.cli.Frontend;
import alang.diag.*;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import java.util.stream.Stream;
import org.junit.jupiter.api.*;

/**
 * tests/run/NAME.al     must compile cleanly (but for the warnings a line `// expect: CODE...` lists, for a
 *                       program whose trap the checker can only warn of); stdout must equal NAME.out;
 *                       NAME.trap (if present) holds the expected trap code and line:col, and optionally
 *                       the trap's message on a second line; NAME.in (if present) is the standard input
 *                       of a fn main(input: str[N]). Files the programs import live in tests/run/lib/.
 * tests/errors/NAME.al  first line `// expect: CODE...` lists the exact set of diagnostic codes;
 *                       an optional `// max-stack: N` line sets the memory budget (default: the
 *                       command line's, 8 MiB).
 *                       NAME.err (if present) holds the diagnostics exactly as `alang check` prints them
 *                       (bin/alang check tests/errors/NAME.al), so that messages and hints are checked too.
 */
class ConformanceTest {

    @TestFactory
    Stream<DynamicTest> runTests() {
        return Harness.files("tests/run", ".al").stream().map(p -> Harness.dynamicTest(p.getFileName().toString(), () -> {
            Frontend.Result r = Harness.compile(p);
            // A program that traps at run time only because the checker cannot know its values may be warned about
            // (W0307): it says so on a line `// expect: CODES`; any other program checks without a diagnostic.
            Matcher m = EXPECT.matcher(Harness.read(p));
            TreeSet<String> expected = m.find() ? new TreeSet<>(List.of(m.group(1).trim().split("\\s+"))) : new TreeSet<>();
            TreeSet<String> codes = new TreeSet<>();
            for (Diagnostic d : r.diags().all()) codes.add(d.code().name());
            assertEquals(expected, codes, () -> r.diags().renderText());
            assertTrue(r.ok(), () -> r.diags().renderText());
            Harness.Run run = Harness.runMain(r, Harness.input(p));
            String base = p.toString().substring(0, p.toString().length() - 3);
            assertEquals(Harness.read(Path.of(base + ".out")), run.stdout(), "stdout of " + p);
            Path trapFile = Path.of(base + ".trap");
            if (Files.exists(trapFile)) {
                assertNotNull(run.trap(), "expected a trap");
                String got = run.trap().code + " " + run.trap().span.line() + ":" + run.trap().span.col();
                String[] want = Harness.read(trapFile).strip().split("\n", 2);
                assertEquals(want[0], got);
                if (want.length > 1) assertEquals(want[1], run.trap().getMessage(), "trap message of " + p);
            } else {
                assertNull(run.trap(), () -> "unexpected trap: " + run.trap().getMessage());
            }
            assertEquals(List.of(), Harness.runTests(r));
        }));
    }

    private static final Pattern EXPECT = Pattern.compile("^// expect: (.*)$", Pattern.MULTILINE);
    @TestFactory
    Stream<DynamicTest> errorTests() {
        return Harness.files("tests/errors", ".al").stream().map(p -> Harness.dynamicTest(p.getFileName().toString(), () -> {
            String text = Harness.read(p);
            Matcher m = EXPECT.matcher(text);
            assertTrue(m.find(), "missing // expect: line");
            TreeSet<String> expected = new TreeSet<>(List.of(m.group(1).trim().split("\\s+")));
            String name = Harness.name(p);
            Frontend.Result r = Frontend.compile(new Source(name, text), Harness.budget(text));
            TreeSet<String> got = new TreeSet<>();
            for (Diagnostic d : r.diags().all()) got.add(d.code().name());
            assertEquals(expected, got, () -> r.diags().renderText());
            for (Diagnostic d : r.diags().all()) assertTrue(d.span().line() > 0, "diagnostic without location: " + d);
            Path errFile = Path.of(p.toString().substring(0, p.toString().length() - 3) + ".err");
            if (Files.exists(errFile)) {
                assertEquals(Harness.read(errFile), r.diags().renderText(), "diagnostics of " + name);
            }
        }));
    }
}
