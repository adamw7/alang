package alang.cli;

import static alang.cli.CliRun.run;
import static org.junit.jupiter.api.Assertions.*;

import alang.Harness;
import alang.util.Json;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

/** `alang verify`: its report as text and as JSON, and its exit code. */
class VerifyCommandTest {
    @TempDir
    Path dir;

    private Path write(String name, String text) throws IOException {
        Path p = dir.resolve(name);
        Files.writeString(p, text, StandardCharsets.UTF_8);
        return p;
    }

    /** tests/verify/NAME.al: the report must equal NAME.out, and the exit code is 1, since each shows a check that fails. */
    @TestFactory
    Stream<DynamicTest> theReportMatchesTheGoldenFile() {
        return Harness.files("tests/verify", ".al").stream().map(p -> Harness.dynamicTest(p.getFileName().toString(), () -> {
            CliRun r = run("verify", p.toString());
            String base = p.toString().substring(0, p.toString().length() - 3);
            assertEquals(Harness.read(Path.of(base + ".out")), r.out(), "report of " + p);
            assertEquals("", r.err());
            assertEquals(1, r.code());
        }));
    }

    @Test
    void aProgramWhoseChecksAllHoldExitsZero() throws IOException {
        Path p = write("ok.al", """
            fn half_mean(a: i32, b: i32) -> i32
                requires a >= 0 and b >= 0
                ensures result >= 0
            {
                return a / 2 + b / 2;
            }

            fn total(xs: [i64; 4]) -> i64
                requires xs[0] >= 0 and xs[0] <= 1000
            {
                return xs[0] * 2;
            }

            test "called" {
                assert half_mean(2, 4) == 3;
                assert total([5, 0, 0, 0]) == 10;
            }
            """);
        CliRun r = run("verify", p.toString());
        assertEquals(0, r.code(), r.out());
        assertEquals("", r.err());
        assertEquals("fn half_mean: 6 of 6 check(s) proved\nfn total: 4 of 4 check(s) proved\nverify: 10 of 10 check(s) proved\n",
            r.out());
    }

    @Test
    void jsonNamesEachCheckAndItsCounterexample() throws IOException {
        Path p = write("bad.al", """
            fn half_sum(a: i64, b: i64) -> i64 {
                return (a + b) / 2;
            }
            """);
        CliRun r = run("verify", p.toString(), "--json");
        assertEquals(1, r.code(), r.out());
        Map<?, ?> j = (Map<?, ?>) Json.parse(r.out());
        assertEquals(false, j.get("ok"));
        assertEquals(p.toString(), j.get("file"));
        assertEquals(3, ((Number) j.get("checks")).intValue());
        assertEquals(2, ((Number) j.get("proved")).intValue());
        Map<?, ?> fn = (Map<?, ?>) ((List<?>) j.get("functions")).get(0);
        assertEquals("half_sum", fn.get("name"));
        assertEquals(1, ((Number) fn.get("line")).intValue());
        Map<?, ?> overflow = null;
        for (Object o : (List<?>) fn.get("checks")) {
            Map<?, ?> c = (Map<?, ?>) o;
            if (c.get("proved").equals(false)) overflow = c;
        }
        assertNotNull(overflow, r.out());
        assertEquals("R0001", overflow.get("code"));
        assertEquals("`a + b` fits in i64", overflow.get("check"));
        assertEquals(2, ((Number) overflow.get("line")).intValue());
        assertEquals(13, ((Number) overflow.get("column")).intValue());
        assertEquals(true, overflow.get("fails"));
        Map<?, ?> cx = (Map<?, ?>) overflow.get("counterexample");
        assertEquals(Set.of("a", "b"), cx.keySet());
    }

    @Test
    void aProgramThatDoesNotCompileGetsItsDiagnostics() throws IOException {
        Path p = write("broken.al", "fn f() -> i64 { return nope; }\n");
        CliRun r = run("verify", p.toString());
        assertEquals(1, r.code());
        assertTrue(r.err().contains("nope"), r.err());
        assertEquals("", r.out());
    }

    /** Every example is verified without a crash, and the same way twice. */
    @TestFactory
    Stream<DynamicTest> everyExampleIsVerifiedTheSameWayTwice() {
        return Harness.files("examples", ".al").stream().map(p -> Harness.dynamicTest(p.getFileName().toString(), () -> {
            CliRun first = run("verify", p.toString(), "--json");
            assertEquals("", first.err());
            assertTrue(first.code() == 0 || first.code() == 1, first::toString);
            assertEquals(first, run("verify", p.toString(), "--json"));
        }));
    }
}
