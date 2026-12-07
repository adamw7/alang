package alang.it;

import static org.junit.jupiter.api.Assertions.*;

import alang.Harness;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.stream.Stream;
import org.junit.jupiter.api.*;

/**
 * Every example through the packaged jar, as the README tells a user to run it: `test` passes every test, and `run`
 * prints the golden output, tests/examples/NAME.out, reading examples/NAME.in when main takes the standard input.
 * ExamplesTest checks the same in-process; this checks that the jar a user downloads agrees.
 */
class ExamplesIntegrationTest {
    /** Two JVM start-ups per example, slower on a loaded CI runner than the usual limit allows. */
    private static final Duration LIMIT = Duration.ofSeconds(2 * Alang.COMMAND_SECONDS);

    @TestFactory
    Stream<DynamicTest> examples() {
        return Harness.files("examples", ".al").stream().map(p -> Harness.dynamicTest(Harness.name(p), LIMIT, () -> {
            String name = p.getFileName().toString().replace(".al", "");
            Path examples = Harness.ROOT.resolve("examples");

            Alang.Result tests = Alang.run(examples, "test", p.getFileName().toString(), "--json");
            assertEquals(0, tests.code(), tests::toString);
            Map<?, ?> report = tests.object();
            assertEquals(true, report.get("ok"), tests::toString);
            assertEquals(0, Alang.num(report.get("failed")), tests::toString);

            Path in = examples.resolve(name + ".in");
            byte[] stdin = Files.exists(in) ? Files.readAllBytes(in) : new byte[0];
            Alang.Result run = Alang.runWithInput(examples, stdin, "run", p.getFileName().toString());
            assertEquals(0, run.code(), run::toString);
            assertEquals(Harness.read(Harness.ROOT.resolve("tests/examples/" + name + ".out")), run.out(), run::toString);
        }));
    }
}
