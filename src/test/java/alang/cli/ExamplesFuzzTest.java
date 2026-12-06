package alang.cli;

import static org.junit.jupiter.api.Assertions.*;

import alang.Harness;
import alang.interp.Interpreter;
import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.*;

/**
 * Every example passes {@code alang fuzz}: AGENTS.md tells agents to handle each trap the fuzzer reports
 * before handing tools over, so the examples they learn from must do the same.
 */
class ExamplesFuzzTest {
    @TestFactory
    Stream<DynamicTest> examplesFuzzClean() {
        return Harness.files("examples", ".al").stream().map(p ->
            Harness.dynamicTest(p.getFileName().toString(), Harness.TEST_TIMEOUT.plus(Duration.ofSeconds(20)), () -> {
                Frontend.Result r = Harness.compile(p);
                assertTrue(r.ok(), () -> r.diags().renderText());
                List<Fuzz.Entry> entries = Fuzz.run(r.program(), r.diags().source(), Interpreter.DEFAULT_MAX_STEPS);
                String traps = entries.stream()
                    .flatMap(e -> Stream.concat(
                        e.findings().stream().map(f -> e.name() + ": " + f.trap().getMessage() + " with " + f.input()),
                        e.badResults().stream().map(b -> e.name() + ": bad_result: " + b.message() + " with " + b.input())))
                    .collect(Collectors.joining("\n"));
                assertEquals("", traps, "bin/alang fuzz " + p + " reports traps or bad results");
            }));
    }
}
