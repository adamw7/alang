package alang.it;

import static org.junit.jupiter.api.Assertions.*;

import alang.Harness;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.jar.*;
import java.util.regex.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

/**
 * The jar the release ships, on its own: it starts with nothing but `java -jar`, carries the ANTLR runtime and the
 * resources the commands read, and exits with the codes scripts rely on.
 */
@Timeout(120)
class PackagedJarIntegrationTest {
    @TempDir
    Path dir;

    @Test
    void theManifestStartsTheCliAndTheParserRuntimeIsInside() throws IOException {
        try (JarFile jar = new JarFile(Alang.JAR.toFile())) {
            assertEquals("alang.cli.Main", jar.getManifest().getMainAttributes().getValue(Attributes.Name.MAIN_CLASS));
            assertNotNull(jar.getEntry("alang/cli/Main.class"));
            // Shaded in: the published pom marks the runtime optional, so nothing else would bring it.
            assertNotNull(jar.getEntry("org/antlr/v4/runtime/Parser.class"), "the ANTLR runtime is not in the jar");
            // The signatures of a shaded dependency would not match the merged jar, and the JVM would refuse it.
            List<String> signatures = jar.stream().map(JarEntry::getName)
                .filter(n -> n.matches("META-INF/[^/]+\\.(SF|DSA|RSA)")).toList();
            assertEquals(List.of(), signatures);
        }
    }

    @Test
    void versionIsTheOneInPomXml() {
        String pom = Harness.read(Harness.ROOT.resolve("pom.xml"));
        Matcher m = Pattern.compile("<artifactId>alang</artifactId>\\s*<version>([^<]+)</version>").matcher(pom);
        assertTrue(m.find(), "pom.xml: the project's <version> was not found");
        Alang.Result r = Alang.run(dir, "version");
        assertEquals(new Alang.Result(0, "alang " + m.group(1) + "\n", ""), r);
    }

    @Test
    void helpListsTheCommands() {
        Alang.Result r = Alang.run(dir, "help");
        assertEquals(0, r.code(), r::toString);
        for (String command : List.of("check", "run", "test", "tools", "call", "fuzz", "serve", "build", "fmt", "fix",
                "debug", "deps", "explain", "verify")) {
            assertTrue(r.out().contains("\n  " + command + " "), () -> command + " is missing from help:\n" + r);
        }
    }

    @Test
    void explainReadsTheCatalogFromTheJar() {
        Alang.Result r = Alang.run(dir, "explain", "E0215");
        assertEquals(0, r.code(), r::toString);
        assertTrue(r.out().contains("E0215"), r::toString);
        // The whole catalog, from which docs/ERRORS.md is generated.
        Alang.Result all = Alang.run(dir, "explain", "markdown");
        assertEquals(0, all.code(), all::toString);
        assertEquals(Harness.read(Harness.ROOT.resolve("docs/ERRORS.md")), all.out(),
            "docs/ERRORS.md is not what the jar explains: regenerate it with `bin/alang explain markdown > docs/ERRORS.md`");
    }

    @Test
    void exitCodesTellDiagnosticsTrapsAndUsageErrorsApart() {
        Alang.Result ok = Alang.run(dir, "check", Harness.ROOT.resolve("examples/hello.al").toString());
        assertEquals(0, ok.code(), ok::toString);

        Alang.Result diagnostics = Alang.run(dir, "check", Harness.ROOT.resolve("tests/errors/E0001_and_and.al").toString(), "--json");
        assertEquals(1, diagnostics.code(), diagnostics::toString);
        Map<?, ?> report = diagnostics.object();
        assertEquals(false, report.get("ok"));
        assertEquals("E0001", ((Map<?, ?>) ((List<?>) report.get("diagnostics")).get(0)).get("code"), diagnostics::toString);

        // The list comes from a function, which the checker does not run: known, the trap would be an error (E0901).
        Path trapping = Alang.write(dir, "trap.al", """
            fn main() {
                let xs: list[i64; 2] = pair();
                print(xs[len(xs)]);
            }

            fn pair() -> list[i64; 2] {
                return [1, 2];
            }
            """);
        Alang.Result trap = Alang.run(dir, "run", trapping.toString());
        assertEquals(1, trap.code(), trap::toString);
        assertTrue(trap.err().startsWith("trap[R0003]: index 2 is out of bounds for length 2\n"), trap::toString);

        Alang.Result usage = Alang.run(dir, "no-such-command");
        assertEquals(2, usage.code(), usage::toString);
        Alang.Result missing = Alang.run(dir, "check", dir.resolve("absent.al").toString());
        assertNotEquals(0, missing.code(), missing::toString);
    }
}
