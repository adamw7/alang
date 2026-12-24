package alang.cli;

import static alang.cli.CliRun.run;
import static org.junit.jupiter.api.Assertions.*;

import alang.Harness;
import alang.util.Json;
import java.io.*;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.*;
import org.junit.jupiter.api.io.TempDir;

/**
 * The command line: the JSON reports of `check`, tool calls with malformed JSON, the nesting limit,
 * non-ASCII arguments, the memory budget, captured output, arguments on stdin and the version.
 */
class CliTest {
    @TempDir
    Path dir;

    /**
     * `alang --help` names, after each option, the commands that take it, and so does OPTIONS, which
     * enforces it: the two must agree, or the help sends an agent to an option its command refuses, or
     * hides one it takes.
     */
    @Test
    void helpListsTheCommandsEachOptionTakes() {
        String help = run("--help").out();
        String options = help.substring(help.indexOf("\noptions"), help.indexOf("\nexit codes"));
        Matcher m = Pattern.compile("\n  (-[-a-z]+)[^\n]*((?:\n {4,}[^\n]*)*)").matcher(options);
        int seen = 0;
        while (m.find()) {
            String option = m.group(1);
            String text = m.group().replaceAll("\\s+", " ");
            Set<String> listed = new TreeSet<>();
            Matcher group = Pattern.compile("\\(([^()]*)\\)").matcher(text);
            while (group.find() && listed.isEmpty()) {
                for (String word : group.group(1).split(";")[0].split(", ")) {
                    if (Main.OPTIONS.containsKey(word.strip())) listed.add(word.strip());
                }
            }
            Set<String> taking = new TreeSet<>();
            Main.OPTIONS.forEach((command, accepted) -> {
                if (accepted.contains(option)) taking.add(command);
            });
            if (option.equals("--json")) taking.remove("call"); // "call always prints JSON", and allows it
            assertEquals(taking, listed, "alang --help: the commands that take " + option);
            seen++;
        }
        assertTrue(seen >= 20, "expected the options in alang --help, found " + seen);
    }

    private Path write(String name, String text) throws IOException {
        Path p = dir.resolve(name);
        Files.writeString(p, text, StandardCharsets.UTF_8);
        return p;
    }

    /**
     * A report as the CLI prints it, from the same JSON written readably: one line, a space after each
     * comma and colon, the keys in the same order.
     */
    private static String oneLine(String json) {
        return Json.write(Json.parse(json)) + "\n";
    }

    /**
     * Why the tests of argument bytes do not run on Windows: there a program gets its arguments as UTF-16
     * text, which the POSIX locale does not change and which cannot hold bytes that are not UTF-8, and
     * the tests build the bytes with a POSIX shell.
     */
    private static final String POSIX_ONLY = "arguments are UTF-16 text on Windows, not bytes decoded in a POSIX locale";

    /** "é" in UTF-8 as printf octal escapes, so the bytes do not depend on this JVM's charset. */
    private static final String E_ACUTE = "\\303\\251";

    private void sh(String command) throws Exception {
        Process p = new ProcessBuilder("sh", "-c", command).directory(dir.toFile()).start();
        assertTrue(p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0, command);
    }

    /**
     * Runs the command line in a new JVM under the POSIX locale, where Java on Linux decodes arguments
     * as ASCII and replaces every other byte with U+FFFD (macOS always decodes UTF-8). The shell builds
     * the arguments, so their bytes are exact.
     */
    private CliRun runInPosixLocale(String shellArgs) throws Exception {
        return runInLocale("C", shellArgs);
    }

    /** Runs the command line in a new JVM, with arguments that a POSIX shell builds from {@code shellArgs}. */
    private CliRun runInLocale(String locale, String shellArgs) throws Exception {
        return start(locale, new ProcessBuilder("sh", "-c", "exec \"$ALANG_JAVA\" -cp \"$ALANG_CP\" alang.cli.Main " + shellArgs),
            new byte[0], false);
    }

    /**
     * Runs the command line in a new JVM with {@code stdin} as its input. With {@code keepStdinOpen},
     * stdin never ends, like that of an agent harness that does not close it: a command that reads it
     * never exits, and the test fails on its time limit.
     */
    private CliRun runProcess(String locale, byte[] stdin, boolean keepStdinOpen, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of(java(), "-cp", System.getProperty("java.class.path"), "alang.cli.Main"));
        command.addAll(List.of(args));
        return start(locale, new ProcessBuilder(command), stdin, keepStdinOpen);
    }

    /** The java launcher of this JVM. */
    private static String java() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    private CliRun start(String locale, ProcessBuilder pb, byte[] stdin, boolean keepStdinOpen) throws Exception {
        pb.directory(dir.toFile());
        Map<String, String> env = pb.environment();
        env.keySet().removeIf(k -> k.startsWith("LC_") || k.equals("LANG") || k.equals("JAVA_TOOL_OPTIONS")
            || k.equals("_JAVA_OPTIONS"));
        env.put("LC_ALL", locale);
        env.put("ALANG_JAVA", java());
        env.put("ALANG_CP", System.getProperty("java.class.path"));
        Process p = pb.start();
        try {
            OutputStream in = p.getOutputStream();
            in.write(stdin);
            if (keepStdinOpen) in.flush();
            else in.close();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            String err = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(p.waitFor(30, TimeUnit.SECONDS), "the JVM did not exit");
            return new CliRun(p.exitValue(), out, err);
        } finally {
            p.destroyForcibly();
        }
    }

    /** The argument was read as typed (the expected output), or refused as a usage error; never changed. */
    private static void assertReadOrRefused(CliRun r, String expected) {
        if (r.code() == 2) {
            assertTrue(r.err().contains("could not be decoded in this host locale"), r.err());
        } else {
            assertEquals(0, r.code(), r.err());
            assertTrue(r.out().contains(expected), () -> "expected " + expected + " in: " + r.out());
        }
    }

    @Test
    void versionIsTheOneInPomXml() throws IOException {
        // The build writes the pom's <version> into alang/version.txt for Main.VERSION; the release
        // archives are named by it, and CI finds them by what `alang version` prints.
        String pom = Files.readString(Path.of("pom.xml"), StandardCharsets.UTF_8);
        Matcher m = Pattern.compile("<artifactId>alang</artifactId>\\s*<version>([^<]+)</version>").matcher(pom);
        assertTrue(m.find(), "pom.xml: the project's <version> was not found");
        assertEquals(new CliRun(0, "alang " + m.group(1) + "\n", ""), run("version"));
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = POSIX_ONLY)
    void nonAsciiArgumentsInThePosixLocaleAreReadOrRefused() throws Exception {
        write("size.al", "tool fn size(text: str[16]) -> i64 {\n    return len(text);\n}\n");
        write("t.al", "test \"caf\u00e9\" {\n    assert true;\n}\n");

        // `call`: len("é") is 2 bytes, never the 6 bytes of two U+FFFD.
        CliRun r = runInPosixLocale("call size.al size \"$(printf '{\"text\": \"" + E_ACUTE + "\"}')\"");
        assertTrue(r.out().contains("\"result\": 2") || r.out().contains("\"code\": \"bad_arguments\""), r.out() + r.err());

        // `--filter`: a changed filter used to match no test, and the run passed with exit code 0.
        assertReadOrRefused(runInPosixLocale("test t.al --filter \"$(printf 'caf" + E_ACUTE + "')\""),
            "1 test(s): 1 passed");

        // A non-ASCII file name used to crash with an InvalidPathException.
        sh("cp size.al \"$(printf 'caf" + E_ACUTE + ".al')\"");
        assertReadOrRefused(runInPosixLocale("check \"$(printf 'caf" + E_ACUTE + ".al')\""), "1 function(s)");
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = POSIX_ONLY)
    void invalidUtf8ArgumentsAreRefusedInAnyLocale() throws Exception {
        write("size.al", "tool fn size(text: str[16]) -> i64 {\n    return len(text);\n}\n");
        // \\377 is never valid UTF-8, so every JVM decodes it as U+FFFD, on Linux and macOS alike.
        CliRun r = runInLocale("C.UTF-8", "check \"$(printf 'size\\377.al')\"");
        assertEquals(2, r.code(), r.out() + r.err());
        assertTrue(r.err().contains("could not be decoded in this host locale"), r.err());
        r = runInLocale("C.UTF-8", "call size.al size \"$(printf '{\"text\": \"\\377\"}')\"");
        assertTrue(r.out().contains("\"code\": \"bad_arguments\""), r.out() + r.err());
    }

    /** `check --json` for a program that compiles: no diagnostics, and the memory report and step bound of every routine. */
    @Test
    void checkJsonReportsMemory() throws IOException {
        Path p = write("ok.al", """
            const LIMIT: i64 = 3;

            fn twice(x: i64) -> i64 {
                return x * 2;
            }

            /// Doubles a number.
            tool fn double(x: i64) -> i64 {
                return twice(x);
            }

            fn main() {
                print(twice(LIMIT));
            }

            test "doubles" {
                assert twice(2) == 4;
            }
            """);
        CliRun r = run("check", p.toString(), "--json");
        assertEquals(0, r.code(), r.err());
        assertEquals(oneLine("""
            {
              "ok": true,
              "file": "FILE",
              "errors": 0,
              "warnings": 0,
              "diagnostics": [],
              "memory": {
                "heap_bytes": 0,
                "static_bytes": 8,
                "max_stack_bytes": 32,
                "routines": [
                  {
                    "name": "fn twice",
                    "frame_bytes": 16,
                    "stack_bytes": 16,
                    "entry_point": false
                  },
                  {
                    "name": "fn double",
                    "frame_bytes": 16,
                    "stack_bytes": 32,
                    "entry_point": true
                  },
                  {
                    "name": "fn main",
                    "frame_bytes": 0,
                    "stack_bytes": 16,
                    "entry_point": true
                  },
                  {
                    "name": "test \\"doubles\\"",
                    "frame_bytes": 0,
                    "stack_bytes": 16,
                    "entry_point": true
                  }
                ]
              },
              "steps": {
                "max_steps": 6,
                "routines": [
                  {
                    "name": "fn twice",
                    "max_steps": 1,
                    "entry_point": false
                  },
                  {
                    "name": "fn double",
                    "max_steps": 2,
                    "entry_point": true
                  },
                  {
                    "name": "fn main",
                    "max_steps": 6,
                    "entry_point": true
                  },
                  {
                    "name": "test \\"doubles\\"",
                    "max_steps": 2,
                    "entry_point": true
                  }
                ]
              }
            }
            """), r.out().replace(Json.write(p.toString()), "\"FILE\""));
        assertEquals("", r.err());
    }

    /** `check --json` for a program that does not compile: errors with and without a hint, a warning, no memory report or step bound. */
    @Test
    void checkJsonReportsDiagnostics() throws IOException {
        Path p = write("bad.al", "fn main() {\n\tlet s: str[4] = \"abcde\";\n    print(nope);\n    return;\n    print(1);\n}\n");
        CliRun r = run("check", p.toString(), "--json");
        assertEquals(1, r.code(), r.err());
        assertEquals(oneLine("""
            {
              "ok": false,
              "file": "FILE",
              "errors": 2,
              "warnings": 1,
              "diagnostics": [
                {
                  "severity": "error",
                  "code": "E0201",
                  "title": "type mismatch",
                  "message": "type mismatch: expected str[4], found str[5]",
                  "line": 2,
                  "column": 18,
                  "length": 7,
                  "source_line": "\\tlet s: str[4] = \\"abcde\\";",
                  "hint": "a str[5] may not fit in str[4]; increase the capacity of the target"
                },
                {
                  "severity": "error",
                  "code": "E0101",
                  "title": "unknown name",
                  "message": "unknown name `nope`",
                  "line": 3,
                  "column": 11,
                  "length": 4,
                  "source_line": "    print(nope);",
                  "hint": null
                },
                {
                  "severity": "warning",
                  "code": "W0301",
                  "title": "unreachable code",
                  "message": "unreachable statement",
                  "line": 5,
                  "column": 5,
                  "length": 9,
                  "source_line": "    print(1);",
                  "hint": "remove it, or move it before the return/break"
                }
              ],
              "memory": null,
              "steps": null
            }
            """), r.out().replace(Json.write(p.toString()), "\"FILE\""));
        assertEquals("", r.err());
    }

    /**
     * Every JSON report is one line. `run`, `test` and `tools` name the file once at the top level, as
     * `check` does: a diagnostic or a trap does not repeat it. `call`, whose caller passed the file, does
     * not name it at all.
     */
    @Test
    void reportsNameTheFileOnce() throws IOException {
        Path p = write("trap.al", """
            /// The item at an index.
            tool fn at(i: i64) -> i64 {
                let xs: [i64; 2] = [1, 2];
                return xs[i];
            }

            // The input (none) and a host fn decide the index: known, the trap would be an error (E0901).
            fn main(input: str[1]) {
                print(at(5 + len(input)));
            }

            fn five() -> i64 {
                return 5;
            }

            host fn index() -> i64;

            test "past the end" with index = five {
                assert at(index()) == 0;
            }
            """);
        CliRun r = CliRun.withInput("", "run", p.toString(), "--json");
        assertEquals(1, r.code(), r.err());
        Map<?, ?> j = reportOn(p, r, 1);
        assertEquals("R0003", ((Map<?, ?>) j.get("trap")).get("code"), r.out());
        assertEquals(BigInteger.valueOf(4), ((Map<?, ?>) j.get("trap")).get("line"), r.out());

        r = run("test", p.toString(), "--json");
        assertEquals(1, r.code(), r.err());
        j = reportOn(p, r, 1);
        Map<?, ?> test = (Map<?, ?>) ((List<?>) j.get("tests")).get(0);
        assertEquals("R0003", ((Map<?, ?>) test.get("trap")).get("code"), r.out());

        r = run("call", p.toString(), "at", "{\"i\": 5}");
        assertEquals(1, r.code(), r.err());
        j = reportOn(p, r, 0);
        assertEquals("R0003", ((Map<?, ?>) j.get("error")).get("code"), r.out());

        Path bad = write("bad.al", "tool fn f() -> i64 {\n    return true;\n}\n\nfn main() {\n}\n");
        for (String cmd : List.of("check", "run", "test", "tools")) {
            r = run(cmd, bad.toString(), "--json");
            assertEquals(1, r.code(), cmd + ": " + r.err());
            j = reportOn(bad, r, 1);
            Map<?, ?> diag = (Map<?, ?>) ((List<?>) j.get("diagnostics")).get(0);
            assertEquals("E0201", diag.get("code"), r.out());
            assertEquals(BigInteger.valueOf(2), diag.get("line"), r.out());
        }
        r = run("call", bad.toString(), "f");
        assertEquals(1, r.code(), r.err());
        j = reportOn(bad, r, 0);
        assertEquals(1, ((List<?>) j.get("diagnostics")).size(), r.out());
    }

    /** The report in {@code r.out()}: one line, naming the file {@code p} at the top level {@code times} times (0 or 1) and nowhere else. */
    private static Map<?, ?> reportOn(Path p, CliRun r, int times) {
        assertTrue(r.out().endsWith("\n") && r.out().indexOf('\n') == r.out().length() - 1, r.out());
        assertEquals(times, r.out().split("\"file\": ", -1).length - 1, r.out());
        assertEquals(times, r.out().split(Pattern.quote(Json.write(p.toString())), -1).length - 1, r.out());
        Map<?, ?> j = (Map<?, ?>) Json.parse(r.out());
        assertEquals(times == 1 ? p.toString() : null, j.get("file"), r.out());
        assertEquals("", r.err());
        return j;
    }

    /**
     * A main that takes a str gets all of the standard input, as bytes; input past its capacity traps before
     * main runs. A main without a parameter never reads stdin, so it cannot wait on a caller that leaves it open.
     */
    @Test
    void mainReadsTheStandardInput() throws IOException {
        Path p = write("count.al", """
            fn main(input: str[8]) {
                let lines: list[str[8]; 9] = split(trim(input), '\\n');
                print(len(input), " bytes, ", len(lines), " lines");
            }
            """);
        CliRun r = run(new ByteArrayInputStream("a\nbc\n".getBytes(StandardCharsets.UTF_8)), "run", p.toString());
        assertEquals(new CliRun(0, "5 bytes, 2 lines\n", ""), r);

        r = run(new ByteArrayInputStream("123456789".getBytes(StandardCharsets.UTF_8)), "run", p.toString(), "--json");
        assertEquals(1, r.code(), r.err());
        Map<?, ?> trap = (Map<?, ?>) ((Map<?, ?>) Json.parse(r.out())).get("trap");
        assertEquals("R0004", trap.get("code"), r.out());
        assertEquals("standard input exceeds str capacity 8 of `input`", trap.get("message"), r.out());
        assertEquals(List.of(BigInteger.ONE, BigInteger.valueOf(9)), List.of(trap.get("line"), trap.get("column")), r.out());

        Path hello = write("hello.al", "fn main() {\n    print(\"hi\");\n}\n");
        InputStream unreadable = new InputStream() {
            @Override
            public int read() {
                throw new AssertionError("stdin was read");
            }
        };
        assertEquals(new CliRun(0, "hi\n", ""), run(unreadable, "run", hello.toString()));
    }

    /**
     * One byte past the capacity of main's str is enough to know that the input does not fit: an input that never
     * ends traps as a long one does, instead of being held in memory first.
     */
    @Test
    void mainReadsNoMoreInputThanItsCapacityAndOneByte() throws IOException {
        Path p = write("first.al", "fn main(input: str[8]) {\n    print(len(input));\n}\n");
        long[] served = {0};
        InputStream endless = new InputStream() {
            @Override
            public int read() {
                served[0]++;
                return 'x';
            }

            @Override
            public int read(byte[] b, int off, int len) {
                Arrays.fill(b, off, off + len, (byte) 'x');
                served[0] += len;
                return len;
            }
        };
        CliRun r = run(endless, "run", p.toString(), "--json");
        assertEquals(1, r.code(), r.err());
        Map<?, ?> trap = (Map<?, ?>) ((Map<?, ?>) Json.parse(r.out())).get("trap");
        assertEquals("standard input exceeds str capacity 8 of `input`", trap.get("message"), r.out());
        assertEquals(9, served[0]);
    }

    /**
     * A diagnostic or trap in an imported file names that file, also in JSON, where the report names the
     * main file once; a call there names it in the trace. The imported file's main, tests and tools are
     * its own: the program has the main, tests and tools of the file given on the command line.
     */
    @Test
    void importedFilesAreNamedAndKeepTheirMainTestsAndTools() throws IOException {
        Files.createDirectories(dir.resolve("lib"));
        Path lib = write("lib/util.al", """
            fn item(i: i64) -> i64 {
                let xs: [i64; 2] = [1, 2];
                return xs[i];
            }

            /// A tool of this file, and a plain function where it is imported.
            tool fn at(i: i64) -> i64 {
                return item(i);
            }

            fn main() {
                print("not this main");
            }

            test "not this test" {
                assert false;
            }
            """);
        Path p = write("prog.al", """
            import "lib/util.al";

            /// Doubles the item at an index.
            tool fn double_at(i: i64) -> i64 {
                return 2 * at(i);
            }

            fn main(input: str[1]) {
                print(double_at(5 + len(input)));
            }

            test "in range" {
                assert double_at(1) == 4;
            }
            """);
        String libPath = Frontend.resolve(p.toString(), "lib/util.al");
        assertEquals(lib.toAbsolutePath().normalize(), Path.of(libPath).toAbsolutePath().normalize());

        CliRun r = CliRun.withInput("", "run", p.toString(), "--json");
        assertEquals(1, r.code(), r.err());
        Map<?, ?> j = (Map<?, ?>) Json.parse(r.out());
        assertEquals(p.toString(), j.get("file"), r.out());
        Map<?, ?> trap = (Map<?, ?>) j.get("trap");
        assertEquals(List.of("R0003", libPath, BigInteger.valueOf(3), "    return xs[i];"),
            List.of(trap.get("code"), trap.get("file"), trap.get("line"), trap.get("source_line")), r.out());
        assertEquals(List.of("fn item (called at " + libPath + ":8:12)", "fn at (called at 5:16)",
            "fn double_at (called at 9:11)", "fn main (entry point, line 8)"), trap.get("trace"), r.out());

        r = CliRun.withInput("", "run", p.toString());
        assertTrue(r.err().contains(" --> " + libPath + ":3:12\n"), r.err());

        r = run("tools", p.toString());
        assertEquals(List.of("double_at"), ((List<?>) Json.parse(r.out())).stream().map(t -> ((Map<?, ?>) t).get("name")).toList(), r.out());

        r = run("test", p.toString());
        assertEquals(new CliRun(0, "test \"in range\" ... ok\n\n1 test(s): 1 passed, 0 failed\n", ""), r);

        write("lib/util.al", Files.readString(lib, StandardCharsets.UTF_8).replace("return item(i);", "return item(true);"));
        r = run("check", p.toString(), "--json");
        assertEquals(1, r.code(), r.err());
        j = (Map<?, ?>) Json.parse(r.out());
        Map<?, ?> diag = (Map<?, ?>) ((List<?>) j.get("diagnostics")).get(0);
        assertEquals(List.of("E0201", libPath, BigInteger.valueOf(8)), List.of(diag.get("code"), diag.get("file"), diag.get("line")), r.out());
    }

    @Test
    void jsonUnicodeEscapes() {
        assertEquals("h\u00e9y", Json.parse("\"h\\u00e9y\""));
        assertEquals("\uD83D\uDE00", Json.parse("\"\\ud83d\\ude00\""));
        for (String bad : new String[] {"\"\\u00\"", "\"\\uZZZZ\"", "\"\\u+041\"", "\"\\u-041\"", "\"\\u\"", "\"\\u12"}) {
            assertThrows(Json.ParseException.class, () -> Json.parse(bad), bad);
        }
    }

    @Test
    void malformedEscapeInToolArgumentsIsAJsonError() throws IOException {
        Path p = write("t.al", "/// Echo.\ntool fn echo(s: str[8]) -> str[8] { return s; }\n");
        CliRun r = run("call", p.toString(), "echo", "{\"s\": \"\\uZZZZ\"}");
        assertEquals(1, r.code(), r.err());
        assertTrue(r.out().startsWith("{\"ok\": false, \"error\": {\"code\": \"bad_json\""), r.out());
        assertEquals("", r.err());
    }

    @Test
    void tooDeeplyNestedProgramsGetE0404() throws Exception {
        // Each of these used to exhaust the stack somewhere between a few hundred and a few thousand
        // levels, depending on the machine. Now the limit is fixed and checked before anything recurses.
        String plus = "fn main() { let x: i64 = " + "1 + ".repeat(3000) + "1; print(x); }\n";
        StringBuilder consts = new StringBuilder("fn main() { print(C0); }\n");
        StringBuilder types = new StringBuilder("fn main() { print(1); }\n");
        for (int i = 0; i < 3000; i++) {
            consts.append("const C").append(i).append(": i64 = C").append(i + 1).append(" + 1;\n");
            types.append("struct S").append(i).append(" {\n    next: S").append(i + 1).append(",\n}\n");
        }
        consts.append("const C3000: i64 = 0;\n");
        types.append("struct S3000 {\n    v: i64,\n}\n");
        for (String program : new String[] {plus, consts.toString(), types.toString(), callChain(3000)}) {
            CliRun r = run("check", write("deep.al", program).toString());
            assertEquals(1, r.code(), r.err());
            assertTrue(r.err().startsWith("error[E0404]: "), r.err());
        }
    }

    /** main calls g0, which calls g1, and so on: main weighs 3, each g 2 and the last one 1. */
    private static String callChain(int length) {
        StringBuilder sb = new StringBuilder("fn main() { print(g0()); }\n");
        for (int i = 0; i < length; i++) {
            sb.append("fn g").append(i).append("() -> i64 { return g").append(i + 1).append("() + 1; }\n");
        }
        return sb.append("fn g").append(length).append("() -> i64 { return 0; }\n").toString();
    }

    /**
     * Programs right at the limit (the deepest-recursing constructs: parentheses, and calls in the
     * interpreter) are checked, run and compiled on this test's default thread stack; one more level
     * is E0404. This is what keeps the limit safe on the machines CI runs on.
     */
    @Test
    void programsAtTheNestingLimitWork() throws Exception {
        String parens127 = "fn main() { let x: i64 = " + "(".repeat(127) + "1" + ")".repeat(127) + "; print(x); }\n";
        String parens128 = "fn main() { let x: i64 = " + "(".repeat(128) + "1" + ")".repeat(128) + "; print(x); }\n";
        for (String[] ok : new String[][] {{parens127, "1"}, {callChain(62), "62"}}) {
            Path p = write("limit.al", ok[0]);
            CliRun r = run("run", p.toString());
            assertEquals(0, r.code(), r.err());
            assertEquals(ok[1] + "\n", r.out());
            assertEquals(0, run("build", p.toString(), "-o", dir.resolve("limit.c").toString()).code());
        }
        for (String tooDeep : new String[] {parens128, callChain(63)}) {
            CliRun r = run("check", write("deep.al", tooDeep).toString());
            assertTrue(r.err().startsWith("error[E0404]: "), r.err());
        }
    }

    @Test
    void negativeZeroKeepsItsSignInToolCalls() throws IOException {
        // BigDecimal and BigInteger have no negative zero, so a result of -0.0 came back as 0.0 and an
        // argument of -0.0 arrived as 0.0, although print tells them apart.
        Path p = write("t.al", "/// Negates.\ntool fn neg(d: f64) -> f64 { print(d); return -d; }\n"
            + "/// Negates.\ntool fn neg32(d: f32) -> f32 { return -d; }\n"
            + "/// Identity.\ntool fn id(x: i64) -> i64 { return x; }\n");
        assertEquals("{\"ok\": true, \"result\": -0.0, \"stdout\": \"0.0\\n\", \"steps\": 3}\n", run("call", p.toString(), "neg", "{\"d\": 0}").out());
        assertEquals("{\"ok\": true, \"result\": 0.0, \"stdout\": \"-0.0\\n\", \"steps\": 3}\n", run("call", p.toString(), "neg", "{\"d\": -0.0}").out());
        assertEquals("{\"ok\": true, \"result\": 0.0, \"stdout\": \"-0.0\\n\", \"steps\": 3}\n", run("call", p.toString(), "neg", "{\"d\": -0e5}").out());
        assertEquals("{\"ok\": true, \"result\": -0.0, \"stdout\": \"\", \"steps\": 1}\n", run("call", p.toString(), "neg32", "{\"d\": 0.0}").out());
        // Written as an integer, -0 is the integer 0 (as jsonIsReadStrictly expects), and an integer
        // parameter takes -0.0 as 0.
        assertEquals("{\"ok\": true, \"result\": -0.0, \"stdout\": \"0.0\\n\", \"steps\": 3}\n", run("call", p.toString(), "neg", "{\"d\": -0}").out());
        assertEquals("{\"ok\": true, \"result\": 0, \"stdout\": \"\", \"steps\": 1}\n", run("call", p.toString(), "id", "{\"x\": -0.0}").out());
    }

    @Test
    void integerArgumentsWithHugeExponentsAreRejectedQuickly() throws IOException {
        // Converting these exactly used to run for minutes.
        Path p = write("t.al", "/// Identity.\ntool fn id(x: i64) -> i64 { return x; }\n");
        CliRun big = run("call", p.toString(), "id", "{\"x\": 1e100000000}");
        assertEquals(1, big.code(), big.err());
        assertTrue(big.out().contains("\"message\": \"x: 1E+100000000 is out of range for i64"), big.out());
        CliRun tiny = run("call", p.toString(), "id", "{\"x\": 1e-100000000}");
        assertEquals(1, tiny.code(), tiny.err());
        assertTrue(tiny.out().contains("\"message\": \"x: expected an integer, found 1E-100000000\""), tiny.out());
        assertEquals("{\"ok\": true, \"result\": 0, \"stdout\": \"\", \"steps\": 1}\n", run("call", p.toString(), "id", "{\"x\": 0e-100000000}").out());
        assertEquals("{\"ok\": true, \"result\": 1, \"stdout\": \"\", \"steps\": 1}\n", run("call", p.toString(), "id", "{\"x\": 100e-2}").out());
        assertEquals("{\"ok\": true, \"result\": -9223372036854775808, \"stdout\": \"\", \"steps\": 1}\n",
            run("call", p.toString(), "id", "{\"x\": -9.223372036854775808e18}").out());
    }

    @Test
    void f32ArgumentsAreRoundedOnce() throws IOException {
        // Just above halfway between 1 and the next f32: via f64 it would land on the halfway point and round down.
        Path p = write("t.al", "/// Identity.\ntool fn id(x: f32) -> bool { return x != 1.0; }\n");
        assertEquals("{\"ok\": true, \"result\": true, \"stdout\": \"\", \"steps\": 1}\n",
            run("call", p.toString(), "id", "{\"x\": 1.00000005960464477539062500000001}").out());
    }

    /** `steps` is the cost of a call that ran, trap or not; a call refused before it ran has none. */
    @Test
    void callsReportTheStepsTheyRan() throws IOException {
        Path p = write("t.al", """
            tool fn total_of(n: i64) -> i64 {
                var total: i64 = 0;
                for i in 0..n {
                    total += 10 / (3 - i);
                }
                return total;
            }
            """);
        // var, for, two iterations of one step each plus the +=, return: 7.
        assertEquals("{\"ok\": true, \"result\": 8, \"stdout\": \"\", \"steps\": 7}\n",
            run("call", p.toString(), "total_of", "{\"n\": 2}").out());
        // The fourth iteration divides by zero at its += , the tenth step.
        Map<?, ?> trap = (Map<?, ?>) Json.parse(run("call", p.toString(), "total_of", "{\"n\": 5}").out());
        assertEquals("R0002", ((Map<?, ?>) trap.get("error")).get("code"), trap.toString());
        assertEquals(BigInteger.valueOf(10), trap.get("steps"), trap.toString());
        assertEquals("{\"ok\": false, \"error\": {\"code\": \"bad_arguments\", \"message\": \"n: expected an integer\"}}\n",
            run("call", p.toString(), "total_of", "{\"n\": \"2\"}").out());
    }

    /**
     * A step is a statement, or the time one takes spent on data: a builtin that goes through a str costs a
     * step for every 128 bytes (Meter.UNITS_PER_STEP), so the budget bounds the time a call takes.
     */
    @Test
    void stepsCountTheDataABuiltinGoesThrough() throws IOException {
        Path p = write("t.al", """
            tool fn find_b(s: str[65536]) -> i64 {
                return index_of(s, "b");
            }

            tool fn occurrences(s: str[65536], pattern: str[512]) -> i64 {
                return count(s, pattern);
            }
            """);
        // The return, then 1 + 1 bytes for "b" and its copy, 16 for the search, and a byte for each of the
        // positions it looks at: 1 + (60018 / 128) and 1 + (30018 / 128) steps.
        String a60k = "a".repeat(60000);
        assertEquals("{\"ok\": true, \"result\": -1, \"stdout\": \"\", \"steps\": 469}\n",
            run("call", p.toString(), "find_b", "{\"s\": \"" + a60k + "\"}").out());
        assertEquals("{\"ok\": true, \"result\": -1, \"stdout\": \"\", \"steps\": 235}\n",
            run("call", p.toString(), "find_b", "{\"s\": \"" + "a".repeat(30000) + "\"}").out());
        // A pattern that almost matches everywhere costs its length at every position: one statement, yet
        // past a budget of 100 000 steps, which once let it run for as long as it took.
        CliRun r = run("call", p.toString(), "occurrences",
            "{\"s\": \"" + a60k + "\", \"pattern\": \"" + "a".repeat(300) + "b\"}", "--max-steps", "100000");
        assertEquals(1, r.code(), r.out());
        assertTrue(r.out().contains("\"code\": \"R0011\""), r.out());
        assertEquals(r, run("call", p.toString(), "occurrences",
            "{\"s\": \"" + a60k + "\", \"pattern\": \"" + "a".repeat(300) + "b\"}", "--max-steps", "100000"),
            "the same budget stops at the same point");
    }

    /** print writes its line whole: a budget that runs out while it is written stops the run after the line. */
    @Test
    void aPrintThatUsesUpTheBudgetWritesItsLineWhole() throws IOException {
        Path p = write("p.al", """
            fn main() {
                var xs: list[i64; 1000] = [];
                for i in 0..1000 {
                    push(mut xs, i);
                }
                print(xs);
                print("after");
            }
            """);
        // Filling the list takes about 2000 steps, and writing its 1000 numbers about 1100 more.
        CliRun r = run("run", p.toString(), "--max-steps", "2500");
        assertEquals(1, r.code(), r.err());
        assertTrue(r.out().startsWith("[0, 1, 2, ") && r.out().endsWith(", 998, 999]\n"), r.out());
        assertTrue(r.err().startsWith("trap[R0011]: step budget of 2500 steps exhausted\n --> " + p + ":6:5\n"), r.err());
    }

    /**
     * What each operation on data costs is part of what a run reports, as its output is: this program does
     * every one 128 times, so that a unit more or less for any of them changes its steps.
     */
    @Test
    void everyOperationOnDataCostsWhatItDid() throws IOException {
        Path p = write("costs.al", """
            // Every operation the meter charges for, 128 times over, so that each unit a charge adds shows in the steps.
            const TEXT: str[64] = "alpha,beta,gamma delta";

            struct Rec {
                key: i64,
                name: str[8],
            }

            enum Shape {
                Dot,
                Box(i64, str[8]),
            }

            fn same(s: str[16]) -> str[16] {
                return s;
            }

            fn main() {
                let digits: str[32] = "12345678901234567890123";
                let wide: str[64] = "hello world";
                let recs: list[Rec; 4] = [Rec(key: 2, name: "b"), Rec(key: 1, name: "a"), Rec(key: 2, name: "a")];
                let shapes: list[Shape; 4] = [Shape.Box(1, "x"), Shape.Dot, Shape.Box(1, "w")];
                let pairs: list[(i64, str[8]); 4] = [(2, "b"), (1, "z"), (2, "a")];
                let grid: [i64; 4] = [4, 3, 2, 1];
                var out: str[2048] = "";
                var total: i64 = 0;
                for i in 0..128 {
                    // Copies, widening, conversions and literals.
                    let a: str[64] = wide;
                    let b: list[Rec; 4] = recs;
                    let c: [i64; 4] = grid;
                    let w: list[Rec; 8] = recs;
                    let n: str[16] = str[16](a);
                    let m2: list[Rec; 3] = list[Rec; 3](b);
                    let z: [i64; 3] = [0; 3];
                    var m: map[i64, i64; 8] = [(5, 1), (1, 2), (3, 3)];
                    var s: set[i64; 8] = [4, 2, 6];
                    let mc: map[i64, i64; 8] = m;
                    m[2] = 9;
                    insert(mut s, 3);
                    let gone_m: bool = remove(mut m, 1);
                    let gone_s: bool = remove(mut s, 2);
                    if gone_m and gone_s {
                        total += 1;
                    }
                    total += get_or(m, 3, 0) + len(mc) + len(n) + len(m2) + z[0] + c[0] + len(w);
                    if contains(s, 6) and contains(m, 5) {
                        total += 1;
                    }
                    clear(mut m);
                    // Text.
                    total += index_of(TEXT, "gamma") + count(TEXT, 'a') + count(recs, Rec(key: 1, name: "a")) + index_of(grid, 2);
                    if starts_with(TEXT, "alp") and ends_with(TEXT, "ta") and contains(TEXT, "beta") {
                        total += 1;
                    }
                    let t: str[64] = trim(TEXT);
                    let up: str[64] = to_upper(t);
                    let sl: str[64] = TEXT[1..9];
                    let ls: list[Rec; 4] = slice(recs, 0, 2);
                    let sc: str[64] = slice_chars(TEXT, 2, 6);
                    let cs: list[u32; 64] = chars(sl);
                    total += char_count(up) + len(sc) + len(cs) + len(ls);
                    if is_utf8(sl) and not is_int(digits) and is_float(digits) {
                        total += 1;
                    }
                    let parts: list[str[16]; 8] = split(TEXT, ',');
                    let ws: list[str[16]; 8] = words(TEXT);
                    var tw: list[str[16]; 8] = [];
                    let fit: bool = try_words(mut tw, wide);
                    if fit {
                        total += len(tw);
                    }
                    let joined: str[64] = join(parts, "+");
                    let rep: str[128] = replace(TEXT, "a", "AA");
                    for p in split(TEXT, ',') {
                        total += len(p);
                    }
                    for q in words(TEXT) {
                        total += len(q);
                    }
                    total += len(ws) + len(joined) + len(rep);
                    // Ordering and sorting.
                    var rs: list[Rec; 4] = recs;
                    sort(mut rs);
                    reverse(mut rs);
                    var letters: str[64] = TEXT;
                    sort(mut letters);
                    reverse(mut letters);
                    var g: [i64; 4] = grid;
                    sort(mut g);
                    reverse(mut g);
                    var xs: list[i64; 8] = [5, 3, 9];
                    insert(mut xs, 0, 7);
                    let x0: i64 = remove(mut xs, 1);
                    total += i64(letters[0]) + g[0] + x0 + compare(recs[0], recs[2]) + compare(shapes[0], shapes[2]) + compare(pairs[0], pairs[2]);
                    total += compare(recs, rs) + compare(a, wide) + compare(TEXT, wide);
                    if recs == rs or a == wide or shapes[0] == shapes[2] {
                        total += 1;
                    }
                    match a {
                        "hello world" => { total += 1; }
                        _ => { }
                    }
                    // The text of values.
                    append(mut out, wide, recs, shapes, pairs, s, mc, grid, fixed(1.5, 2), pad_left(i, 6, '0'));
                    append(mut out, sqrt(2.0), atan2(1.0, 2.0), pow(2.0, 0.5), 3.25);
                    let padded: str[16] = pad_left(i, 8, ' ');
                    let fx: str[32] = fixed(2.5, 3);
                    total += len(out) + len(padded) + len(fx) + len(same("abc"));
                    clear(mut out);
                }
                print(total);
            }
            """);
        CliRun r = run("run", p.toString(), "--json");
        assertEquals(0, r.code(), r.out());
        assertEquals("{\"ok\": true, \"file\": " + Json.write(p.toString()) + ", \"diagnostics\": [], \"stdout\": \"72192\\n\", "
            + "\"trap\": null, \"steps\": 36217}\n", r.out());
    }

    /** A budget used up by work on data traps at the statement that did the work, even before the first. */
    @Test
    void aBudgetUsedUpByDataTrapsWhereTheWorkIs() throws IOException {
        // The list that small() returns is widened by main's let, after the call has returned.
        Path p = write("widen.al", """
            fn small() -> list[i64; 4] {
                return [1, 2, 3];
            }

            fn main() {
                let big: list[i64; 100000] = small();
                print(len(big));
            }
            """);
        CliRun r = run("run", p.toString(), "--max-steps", "100");
        assertTrue(r.err().startsWith("trap[R0011]: step budget of 100 steps exhausted\n --> " + p + ":6:5\n"), r.err());
        // A precondition runs before any statement: its work is the call's.
        Path q = write("first.al", """
            /// Needs some text.
            tool fn check(s: str[65536]) -> i64
                requires len(trim(s)) > 0
            {
                return 1;
            }
            """);
        Map<?, ?> error = (Map<?, ?>) ((Map<?, ?>) Json.parse(run("call", q.toString(), "check",
            "{\"s\": \"" + "x".repeat(10000) + "\"}", "--max-steps", "100").out()))
            .get("error");
        assertEquals("R0011", error.get("code"), error.toString());
        assertEquals(BigInteger.valueOf(2), error.get("line"), error.toString());
    }

    /** --timeout stops a call that runs too long, as a backstop to the step budget; it is not a trap. */
    @Test
    void aCallPastItsTimeLimitIsStopped() throws IOException {
        Path p = write("t.al", """
            tool fn spin(n: i64) -> i64 {
                var s: i64 = 0;
                for i in 0..n {
                    s = wrapping_add(s, i);
                }
                return s;
            }
            """);
        CliRun r = run("call", p.toString(), "spin", "{\"n\": 1000000000000000}", "--max-steps", "0", "--timeout", "0.2");
        assertEquals(1, r.code(), r.out());
        Map<?, ?> report = (Map<?, ?>) Json.parse(r.out());
        assertEquals(Json.obj("code", "timeout", "message", "the call ran longer than its time limit of 0.2 s (--timeout)"),
            report.get("error"), r.out());
        assertTrue(((BigInteger) report.get("steps")).signum() > 0, r.out());
        // A call that ends in time is not affected.
        assertEquals("{\"ok\": true, \"result\": 3, \"stdout\": \"\", \"steps\": 9}\n",
            run("call", p.toString(), "spin", "{\"n\": 3}", "--timeout", "0.2").out());

        assertEquals(2, run("call", p.toString(), "spin", "{\"n\": 3}", "--timeout", "-1").code());
        assertTrue(run("call", p.toString(), "spin", "{\"n\": 3}", "--timeout", "-1").out()
            .contains("--timeout must be 0 (no limit) or more seconds, found -1"));
        assertTrue(run("call", p.toString(), "spin", "{\"n\": 3}", "--timeout", "soon").out()
            .contains("--timeout expects a number of seconds, such as 60 or 0.5, found `soon`"));
        CliRun run = run("run", p.toString(), "--timeout", "1");
        assertEquals(2, run.code(), run.err());
        assertTrue(run.err().contains("--timeout does not apply to `alang run`"), run.err());
    }

    @Test
    void negativeSizesAreReportedAsNegative() throws IOException {
        CliRun r = run("check", write("t.al", "fn main() { let s: str[-1] = \"\"; }\n").toString());
        assertTrue(r.err().startsWith("error[E0210]: string capacity must be between 1 and 1048576, found -1\n"), r.err());
    }

    @Test
    void deeplyNestedJsonArgumentsAreAJsonError() throws IOException {
        Path p = write("t.al", "/// Identity.\ntool fn id(x: i64) -> i64 { return x; }\n");
        CliRun r = run("call", p.toString(), "id", "{\"x\": " + "[".repeat(5000) + "]".repeat(5000) + "}");
        assertEquals(1, r.code(), r.err());
        assertTrue(r.out().startsWith("{\"ok\": false, \"error\": {\"code\": \"bad_json\""), r.out());
    }

    @Test
    void callWithoutArgumentsDoesNotReadStdin() throws Exception {
        // `call` used to read its arguments from stdin whenever argv had none, so a call to a tool
        // without parameters waited forever on a caller that left stdin open.
        write("one.al", "tool fn one() -> i64 {\n    return 1;\n}\n");
        CliRun r = runProcess("C.UTF-8", new byte[0], true, "call", "one.al", "one");
        assertEquals(0, r.code(), r.out() + r.err());
        assertTrue(r.out().contains("\"result\": 1"), r.out());
    }

    /**
     * `serve` answers on stdout and writes nothing else there: a warning goes to stderr, and a program
     * with errors starts no server. It stops when stdin ends.
     */
    @Test
    void serveKeepsStdoutForTheProtocol() throws Exception {
        write("one.al", "fn two() -> i64 {\n    return 2;\n}\n\ntool fn one() -> i64 {\n    two();\n    return 1;\n}\n");
        String session = "{\"jsonrpc\": \"2.0\", \"id\": 1, \"method\": \"initialize\", \"params\": {}}\n"
            + "{\"jsonrpc\": \"2.0\", \"method\": \"notifications/initialized\"}\n"
            + "{\"jsonrpc\": \"2.0\", \"id\": 2, \"method\": \"tools/call\", \"params\": {\"name\": \"one\"}}\n";
        CliRun r = runProcess("C.UTF-8", session.getBytes(StandardCharsets.UTF_8), false, "serve", "one.al");
        assertEquals(0, r.code(), r.out() + r.err());
        String[] lines = r.out().split("\n");
        assertEquals(2, lines.length, r.out());
        assertTrue(lines[0].startsWith("{\"jsonrpc\": \"2.0\", \"id\": 1, \"result\": {\"protocolVersion\": "), lines[0]);
        assertEquals("{\"jsonrpc\": \"2.0\", \"id\": 2, \"result\": {\"content\": [{\"type\": \"text\", \"text\": "
            + "\"{\\\"ok\\\": true, \\\"result\\\": 1, \\\"stdout\\\": \\\"\\\", \\\"steps\\\": 3}\"}], "
            + "\"structuredContent\": {\"result\": 1}, \"isError\": false}}", lines[1]);
        assertTrue(r.err().startsWith("warning[W0302]: "), r.err());
        // Stderr is the operator's log: what is served, each call, and the end.
        assertTrue(r.err().contains("alang: serving 1 tool(s) and 1 skill(s) of one.al over stdio\n"), r.err());
        assertTrue(r.err().contains("alang: call `one`: ok, 3 steps\n"), r.err());
        assertTrue(r.err().endsWith("alang: stdin ended; stopped\n"), r.err());

        write("bad.al", "tool fn bad() -> i64 {\n    return true;\n}\n");
        r = runProcess("C.UTF-8", session.getBytes(StandardCharsets.UTF_8), false, "serve", "bad.al");
        assertEquals(1, r.code(), r.err());
        assertEquals("", r.out());
        assertTrue(r.err().startsWith("error[E0201]: ") && r.err().endsWith("check failed: 1 error(s)\n"), r.err());
    }

    /** `serve --skills DIR` serves the skills in DIR; skills a host would refuse stop it before it starts. */
    @Test
    void serveSkills() throws Exception {
        write("one.al", "/// One.\ntool fn one() -> i64 {\n    return 1;\n}\n");
        Files.createDirectories(dir.resolve("skills/counting"));
        write("skills/counting/SKILL.md", "---\nname: counting\ndescription: Count with the one tool.\n---\nCall `one`.\n");
        String session = "{\"jsonrpc\": \"2.0\", \"id\": 1, \"method\": \"skills/list\", \"params\": {}}\n";
        CliRun served = CliRun.withInput(session, "serve", dir.resolve("one.al").toString(), "--skills", dir.resolve("skills").toString());
        assertEquals(0, served.code(), served.err());
        String answer = served.out();
        assertTrue(answer.contains("\"frontmatter\": {\"name\": \"counting\", \"description\": \"Count with the one tool.\"}"), answer);

        write("skills/counting/SKILL.md", "---\nname: count\ndescription: Count.\n---\n");
        CliRun r = run("serve", dir.resolve("one.al").toString(), "--skills", dir.resolve("skills").toString());
        assertEquals(2, r.code(), r.err());
        assertTrue(r.err().contains("--skills: ") && r.err().contains("the name `count` must be the skill's directory's name, `counting`"), r.err());

        Files.createDirectories(dir.resolve("empty"));
        r = run("serve", dir.resolve("one.al").toString(), "--skills", dir.resolve("empty").toString());
        assertEquals(2, r.code(), r.err());
        assertTrue(r.err().contains("--skills: no skill in "), r.err());

        // The built-in skill is served beside them, unless --no-alang-skill; then it takes none to serve none.
        assertTrue(answer.contains("\"uri\": \"skill://alang/SKILL.md\", \"frontmatter\": {\"name\": \"alang\""), answer);
        session = "{\"jsonrpc\": \"2.0\", \"id\": 1, \"method\": \"skills/list\", \"params\": {}}\n";
        r = runProcess("C.UTF-8", session.getBytes(StandardCharsets.UTF_8), false, "serve", "one.al", "--no-alang-skill");
        assertEquals(0, r.code(), r.err());
        assertTrue(r.out().contains("\"code\": -32601"), r.out());
        assertTrue(r.err().contains("alang: serving 1 tool(s) of one.al over stdio\n"), r.err());
        r = runProcess("C.UTF-8", session.getBytes(StandardCharsets.UTF_8), false, "serve", "one.al");
        assertEquals(0, r.code(), r.err());
        assertTrue(r.out().contains("\"skills\": [{\"uri\": \"skill://alang/SKILL.md\""), r.out());
        r = run("check", dir.resolve("one.al").toString(), "--no-alang-skill");
        assertEquals(2, r.code());
        assertTrue(r.err().contains("--no-alang-skill does not apply to `alang check`"), r.err());

        r = run("check", dir.resolve("one.al").toString(), "--skills", "x");
        assertEquals(2, r.code());
        assertTrue(r.err().contains("--skills does not apply to `alang check`"), r.err());
    }

    /** A token or key that other users can read is a warning in serve's log, first, with the chmod that fixes it. */
    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = POSIX_ONLY)
    void serveWarnsOfSecretFilesOthersCanRead() throws Exception {
        write("bad.al", "fn main() {\n    let x: i64 = ;\n}\n");
        Path token = write("token.txt", "s3cret-token-0123456789\n");
        Files.setPosixFilePermissions(token, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
        CliRun r = run("serve", dir.resolve("bad.al").toString(), "--http", "0", "--token-file", token.toString());
        assertEquals(1, r.code(), r.err());
        List<Map<?, ?>> events = r.err().lines().<Map<?, ?>>map(l -> (Map<?, ?>) Json.parse(l)).toList();
        assertEquals("warning", events.get(0).get("event"), r.err());
        assertEquals("--token-file", events.get(0).get("option"));
        String detail = (String) events.get(0).get("detail");
        assertTrue(detail.contains("can be read by its group and other users: anyone who reads it can call the tools"), detail);
        assertTrue(detail.endsWith("chmod 600 " + token), detail);
        assertEquals("check_failed", events.get(1).get("event"));

        Files.setPosixFilePermissions(token, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        r = run("serve", dir.resolve("bad.al").toString(), "--http", "0", "--token-file", token.toString());
        assertEquals(List.of("check_failed"), r.err().lines().map(l -> ((Map<?, ?>) Json.parse(l)).get("event")).toList(), r.err());

        Files.setPosixFilePermissions(token, java.nio.file.attribute.PosixFilePermissions.fromString("rw----rw-"));
        assertEquals("read and changed by other users", ToolCommands.exposure(token).who());
        Files.setPosixFilePermissions(token, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r---w-"));
        assertEquals("read by its group and changed by other users", ToolCommands.exposure(token).who());
        Files.setPosixFilePermissions(token, java.nio.file.attribute.PosixFilePermissions.fromString("rw-rw-r--"));
        assertEquals("read and changed by its group and read by other users", ToolCommands.exposure(token).who());

        // A file no one else can read can still be replaced: the warning says so, not that it can be read.
        Path spaced = write("my token.txt", "s3cret-token-0123456789\n");
        Files.setPosixFilePermissions(spaced, java.nio.file.attribute.PosixFilePermissions.fromString("rw--w----"));
        assertEquals("changed by its group", ToolCommands.exposure(spaced).who());
        assertFalse(ToolCommands.exposure(spaced).readable());
        r = run("serve", dir.resolve("bad.al").toString(), "--http", "0", "--token-file", spaced.toString());
        detail = (String) ((Map<?, ?>) Json.parse(r.err().lines().findFirst().orElseThrow())).get("detail");
        assertTrue(detail.contains("can be changed by its group: anyone who changes it can set a token of their own"), detail);
        assertTrue(detail.endsWith("chmod 600 '" + spaced + "'"), detail);
    }

    /** A path in a suggested command is one argument, and never an option, whatever it holds. */
    @Test
    void shellQuotesPaths() {
        assertEquals("/srv/token.txt", ToolCommands.shellQuote("/srv/token.txt"));
        assertEquals("'/srv/my secrets/token.txt'", ToolCommands.shellQuote("/srv/my secrets/token.txt"));
        assertEquals("'/srv/it'\\''s; rm -rf x'", ToolCommands.shellQuote("/srv/it's; rm -rf x"));
        assertEquals("./-token", ToolCommands.shellQuote("-token"));
        assertEquals("'./-my token'", ToolCommands.shellQuote("-my token"));
    }

    @Test
    void dashReadsTheArgumentsFromStdinAsStrictUtf8() throws Exception {
        write("size.al", "tool fn size(text: str[16]) -> i64 {\n    return len(text);\n}\n");
        CliRun r = runProcess("C", "{\"text\": \"\u00e9\"}".getBytes(StandardCharsets.UTF_8), false, "call", "size.al", "size", "-");
        assertEquals(0, r.code(), r.out() + r.err());
        assertTrue(r.out().contains("\"result\": 2"), r.out());
        // An invalid byte used to become U+FFFD, 3 bytes long, and the tool ran on text nobody sent.
        r = runProcess("C", new byte[] {'{', '"', 't', 'e', 'x', 't', '"', ':', '"', (byte) 0xFF, '"', '}'}, false, "call", "size.al", "size", "-");
        assertEquals(1, r.code(), r.out() + r.err());
        assertTrue(r.out().contains("\"code\": \"bad_arguments\"") && r.out().contains("not valid UTF-8"), r.out());
    }

    @Test
    void jsonIsReadStrictly() {
        String[] valid = {"0", "-0", "12", "0.5", "-1.5e-3", "1E+5", " \t\n\r1 \r\n", "\"\\ud83d\\ude00\"", "\"\uD83D\uDE00\"",
            "\"\\u0000\""};
        for (String text : valid) Json.parse(text);
        String[] invalid = {
            "01", "-01", "-", "1.", ".5", "1e", "1e+", "+1", "0x10",
            "\u0663", "-\u0663", "1\u0663",             // non-ASCII digits: BigInteger reads them as numbers
            "\f1", "1\u00a0", "\u20281",               // whitespace that JSON does not allow
            "\"a\u0001\"", "\"a\nb\"",                 // raw control characters in a string
            "\"\\ud800\"", "\"\\udc00\"", "\"\\ud800x\"", "\"\\ud800\\u0041\"",  // escapes of lone surrogates
            "\"\uD800\"", "\"\uDC00\"",                // lone surrogates as characters
        };
        for (String text : invalid) assertThrows(Json.ParseException.class, () -> Json.parse(text), text);
        assertEquals(new BigInteger("-0"), Json.parse("-0"));
    }

    @Test
    void floatsInToolCalls() throws IOException {
        Path p = write("f.al", """
            tool fn tenth() -> f32 {
                return 0.1;
            }

            tool fn ratio(a: f64, b: f64) -> list[f64; 2] {
                return [1.0, a / b];
            }

            tool fn narrow(x: f32) -> f32 {
                return x;
            }
            """);
        // The shortest decimal of the f32, not of the double it widens to (0.10000000149011612).
        assertEquals("{\"ok\": true, \"result\": 0.1, \"stdout\": \"\", \"steps\": 1}\n", run("call", p.toString(), "tenth").out());
        // Every float result is written as a float, never as an integer: 123456789.0 used to come back as
        // 123456789 (Python's json reads an int) while 1234567.0 came back as 1234567.0.
        assertEquals("{\"ok\": true, \"result\": [1.0, 123456789.0], \"stdout\": \"\", \"steps\": 1}\n",
            run("call", p.toString(), "ratio", "{\"a\": 123456789, \"b\": 1}").out());
        assertEquals("{\"ok\": true, \"result\": [1.0, 1234567.0], \"stdout\": \"\", \"steps\": 1}\n",
            run("call", p.toString(), "ratio", "{\"a\": 1234567, \"b\": 1}").out());
        assertEquals("{\"ok\": true, \"result\": 16777216.0, \"stdout\": \"\", \"steps\": 1}\n",
            run("call", p.toString(), "narrow", "{\"x\": 16777216}").out());
        assertEquals("{\"ok\": true, \"result\": 1.0E+16, \"stdout\": \"\", \"steps\": 1}\n", run("call", p.toString(), "narrow", "{\"x\": 1e16}").out());
        // NaN and infinities used to come back as null with "ok": true.
        for (String args : new String[] {"{\"a\": 0, \"b\": 0}", "{\"a\": 1, \"b\": 0}"}) {
            CliRun r = run("call", p.toString(), "ratio", args);
            assertEquals(1, r.code(), r.out());
            assertTrue(r.out().startsWith("{\"ok\": false, \"error\": {\"code\": \"bad_result\", \"message\": \"result[1]: "), r.out());
        }
        // The largest f32, as the schema gives it, reads as one; a number just past it rounds to an infinity.
        assertEquals("{\"ok\": true, \"result\": 3.4028235E+38, \"stdout\": \"\", \"steps\": 1}\n",
            run("call", p.toString(), "narrow", "{\"x\": 3.4028235E+38}").out());
        // A number too large for the type rounded to an infinity.
        for (String[] call : new String[][] {{"ratio", "{\"a\": 1e400, \"b\": 1}"}, {"narrow", "{\"x\": 1e39}"}}) {
            CliRun r = run("call", p.toString(), call[0], call[1]);
            assertEquals(1, r.code(), r.out());
            assertTrue(r.out().contains("\"code\": \"bad_arguments\"") && r.out().contains("is out of range for f"), r.out());
        }
    }

    @Test
    void strResultsMustBeUtf8() throws IOException {
        // Bytes that are not UTF-8 used to come back as U+FFFD with "ok": true, so the bytes 0xff 0xc0 and
        // the three bytes of U+FFFD itself gave the same result.
        Path p = write("b.al", """
            struct Named {
                name: str[8],
            }

            tool fn named(xs: list[u8; 8]) -> Named {
                var s: str[8] = "";
                for x in xs {
                    push(mut s, x);
                }
                return Named(name: s);
            }
            """);
        CliRun bad = run("call", p.toString(), "named", "{\"xs\": [104, 105, 255, 192]}");
        assertEquals(1, bad.code(), bad.out());
        assertTrue(bad.out().startsWith("{\"ok\": false, \"error\": {\"code\": \"bad_result\", \"message\": "
            + "\"result.name: the str value is not UTF-8 text (byte 0xff at offset 2)"), bad.out());
        CliRun good = run("call", p.toString(), "named", "{\"xs\": [104, 105, 239, 191, 189]}");
        assertEquals("{\"ok\": true, \"result\": {\"name\": \"hi\uFFFD\"}, \"stdout\": \"\", \"steps\": 13}\n", good.out());
    }

    @Test
    void theDefaultMemoryBudgetStopsProgramsThatWouldExhaustMemory() throws IOException {
        // Each of these passed `check` and then exhausted the JVM's memory: 8 TiB in a local, in a
        // temporary, and in a constant (which `check` itself evaluates).
        String grid = "[[0; 1048576]; 1048576]";
        Path local = write("local.al", "/// Builds 8 TiB.\ntool fn big(n: i64) -> i64 {\n    let g: [[i64; 1048576]; 1048576] = "
            + grid + ";\n    return g[0][0] + n;\n}\n");
        CliRun r = run("call", local.toString(), "big", "{\"n\": 1}");
        assertEquals(1, r.code(), r.out());
        assertTrue(r.out().contains("\"code\": \"E0402\""), r.out());

        Path temporary = write("temporary.al", "fn main() { print(" + grid + "[0][0]); }\n");
        r = run("run", temporary.toString());
        assertEquals(1, r.code(), r.err());
        assertTrue(r.err().startsWith("error[E0402]: fn main needs up to 8796101410816 bytes of stack, more than "
            + "the budget of 8388608 bytes"), r.err());

        Path constant = write("constant.al", "const BIG: [[i64; 1048576]; 1048576] = " + grid + ";\nfn main() { print(BIG[0][0]); }\n");
        r = run("check", constant.toString());
        assertEquals(1, r.code(), r.err());
        assertTrue(r.err().startsWith("error[E0405]: "), r.err());

        // --max-stack sets the budget; 0 turns it off (checked only: running would exhaust memory).
        assertEquals(0, run("check", temporary.toString(), "--max-stack", "0").code());
        Path small = write("small.al", "fn main() { let xs: [i64; 4] = [1, 2, 3, 4]; print(xs); }\n");
        assertEquals(0, run("check", small.toString()).code());
        assertTrue(run("check", small.toString(), "--max-stack", "31").err().startsWith("error[E0402]: "));
    }

    @Test
    void negativeLimitsAreUsageErrors() {
        // They used to mean "no limit" without saying so.
        for (String option : new String[] {"--max-steps", "--max-stack"}) {
            CliRun r = run("run", "missing.al", option, "-1");
            assertEquals(2, r.code(), r.err());
            assertTrue(r.err().contains(option + " must be 0 (no limit) or more"), r.err());
        }
    }

    @Test
    void explainTakesTheFormsItsUsageShows() {
        // `explain --all` and `explain --markdown` used to fail with "unknown option".
        for (String form : new String[] {"--all", "all"}) {
            CliRun r = run("explain", form);
            assertEquals(0, r.code(), r.err());
            assertTrue(r.out().startsWith("E0001: syntax error\n"), r.out());
        }
        for (String form : new String[] {"--markdown", "markdown"}) {
            CliRun r = run("explain", form);
            assertEquals(0, r.code(), r.err());
            assertEquals(Explain.errorsMarkdown(), r.out());
        }
    }

    @Test
    void explainDescribesBuiltins() {
        CliRun r = run("explain", "push");
        assertEquals(0, r.code(), r.err());
        assertTrue(r.out().startsWith("push(mut xs, value)\nAppends one element"), r.out());
        assertTrue(run("explain", "e0201").out().startsWith("E0201: "));
        r = run("explain", "pusj");
        assertEquals(2, r.code());
        assertEquals("alang: no code or builtin function is called pusj (did you mean push?); `alang explain --all` lists them\n", r.err());
        r = run("explain", "E9999");
        assertEquals(2, r.code());
        assertEquals("alang: unknown code E9999; codes look like E0201, W0301 or R0003\n", r.err());
    }

    @Test
    void alangAloneShowsEachCommandInALine() {
        CliRun r = run();
        assertEquals(2, r.code());
        for (String cmd : Main.OPTIONS.keySet()) {
            if (!cmd.startsWith("-")) assertTrue(r.out().contains("\n  " + cmd + " "), cmd + ":\n" + r.out());
        }
        assertTrue(r.out().lines().count() < 45, r.out());
    }

    @Test
    void aFileWithoutACommandSuggestsRun() {
        CliRun r = run("prog.al");
        assertEquals(2, r.code());
        assertEquals("alang: `prog.al` is not a command; did you mean `alang run prog.al`?\n", r.err());
        assertTrue(run("help", "prog.al").err().startsWith("alang: unknown command `prog.al`"));
    }

    @Test
    void helpOfOneCommandLeavesOutWhichCommandsTakeAnOption() {
        String help = run("help", "run").out();
        assertTrue(help.contains("\n  --json             machine-readable output (call always prints JSON)\n"), help);
        assertTrue(help.replaceAll("\\s+", " ").contains("through (default 100000000, 0 = unlimited)"), help);
        for (String cmd : Main.OPTIONS.keySet()) {
            String h = Main.commandHelp(cmd);
            assertFalse(Pattern.compile("\\((check|run|test|serve|debug|build|cover|fmt|deps)[,;)]").matcher(h).find(), h);
            assertTrue(h.lines().allMatch(l -> l.length() <= 110), h);
        }
    }

    @Test
    void testSaysWhenThereAreNoTests() throws IOException {
        String none = write("none.al", "fn main() {\n    print(1);\n}\n").toString();
        CliRun r = run("test", none);
        assertEquals(0, r.code());
        assertEquals("\n0 test(s): 0 passed, 0 failed\n", r.out());
        assertTrue(r.err().startsWith("alang: " + none + " has no tests; add one: test "), r.err());
    }

    @Test
    void mistypedToolsAndArgumentsSuggestTheIntendedOne() throws IOException {
        String file = write("tools.al", """
            tool fn average(scores: list[i64; 4], scale: i64) -> i64 {
                return len(scores) * scale;
            }

            tool fn one() -> i64 {
                return 1;
            }
            """).toString();
        String[][] cases = {
            {"no function `averge` (did you mean `average`?); available tools: [average, one]", "averge", "{}"},
            {"no function `zzzzzz`; available tools: [average, one]", "zzzzzz", "{}"},
            {"score: unknown argument (did you mean `scores`?)", "average", "{\"score\": []}"},
            {"zzzzzz: unknown argument; `average` takes: scores, scale", "average", "{\"zzzzzz\": []}"},
            {"x: unknown argument; `one` takes no arguments", "one", "{\"x\": 1}"},
            {"scores: missing argument of type list[i64; 4]", "average", "{}"},
        };
        for (String[] c : cases) {
            CliRun r = run("call", file, c[1], c[2]);
            assertEquals(1, r.code(), r.out());
            Map<?, ?> error = (Map<?, ?>) ((Map<?, ?>) Json.parse(r.out())).get("error");
            assertEquals(c[0], error.get("message"));
        }
        CliRun r = run("call", file);
        assertEquals(2, r.code());
        assertTrue(r.out().contains("[json-arguments]; available tools: [average, one]"), r.out());
        for (String cmd : new String[] {"debug", "profile"}) {
            r = run(cmd, file, "--call", "averge");
            assertTrue(r.err().contains("(did you mean `average`?)"), cmd + ": " + r.err());
        }
    }

    @Test
    void argumentsACommandDoesNotTakeAreUsageErrors() throws IOException {
        // They used to be ignored: `check -o x.c` wrote no file, and arguments after the file were dropped.
        String hello = write("hello.al", "fn main() {\n    print(1);\n}\n").toString();
        String[][] cases = {
            {"unexpected argument `extra` for `alang run`", "run", hello, "extra"},
            {"unexpected argument `E0201` for `alang explain`", "explain", "E0101", "E0201"},
            {"unexpected argument `now` for `alang version`", "version", "now"},
            {"-o does not apply to `alang check`", "check", hello, "-o", "x.c"},
            {"--filter does not apply to `alang run`", "run", hello, "--filter", "x"},
            {"--max-steps does not apply to `alang check`", "check", hello, "--max-steps", "5"},
            {"--json does not apply to `alang build`", "build", hello, "--json"},
            {"unknown option --verbose", "run", hello, "--verbose"},
            {"unknown option -v", "run", hello, "-v"},
            {"unknown command `bogus`", "bogus", "--json"},
        };
        for (String[] c : cases) {
            CliRun r = run(Arrays.copyOfRange(c, 1, c.length));
            assertEquals(2, r.code(), String.join(" ", c));
            assertTrue(r.err().startsWith("alang: " + c[0]), r.err());
            assertEquals("", r.out());
        }
        assertFalse(Files.exists(dir.resolve("x.c")));
        // `call` takes a file, a tool and its arguments, and reports the extra argument as JSON.
        Path tool = write("one.al", "tool fn one() -> i64 {\n    return 1;\n}\n");
        CliRun r = run("call", tool.toString(), "one", "{}", "extra");
        assertEquals(2, r.code(), r.out());
        assertEquals("{\"ok\": false, \"error\": {\"code\": \"usage_error\", \"message\": \"unexpected argument `extra` for "
            + "`alang call`; see `alang help call`\"}}\n", r.out());
    }

    @Test
    void helpOfOneCommandShowsOnlyTheOptionsItTakes() {
        for (String[] args : new String[][] {{"help", "test"}, {"test", "--help"}, {"test", "x.al", "-h"}}) {
            CliRun r = run(args);
            assertEquals(0, r.code(), r.err());
            assertTrue(r.out().startsWith("usage: alang test <file.al> [options]\n\ncheck, then run every"), r.out());
            for (String option : Main.OPTIONS.get("test")) assertTrue(r.out().contains("\n  " + option + " "), option + ":\n" + r.out());
            assertFalse(r.out().contains("--timeout"), r.out());
            assertEquals("", r.err());
        }
        // Every command has its help, cut from the usage; one that takes no option shows none.
        for (String cmd : Main.OPTIONS.keySet()) assertTrue(Main.commandHelp(cmd).startsWith("usage: alang "), cmd);
        assertEquals("usage: alang version\n\nprint the version\n\n`alang help` lists every command.\n", run("help", "version").out());
        // --help as an option's value is that value.
        CliRun r = run("test", "missing.al", "--filter", "--help");
        assertEquals(2, r.code());
        assertTrue(r.err().startsWith("alang: file not found: missing.al"), r.err());
        r = run("help", "bogus");
        assertEquals(2, r.code());
        assertTrue(r.err().startsWith("alang: unknown command `bogus`"), r.err());
        // A typo after `alang help` suggests the help of the command meant, not running it.
        assertTrue(run("help", "tset").err().startsWith("alang: unknown command `tset` (did you mean `alang help test`?)"));
        // `alang help help` (and `alang help --help`) is the whole usage; it used to call help an unknown command.
        for (String[] args : new String[][] {{"help", "help"}, {"help", "--help"}, {"--help", "-h"}}) {
            r = run(args);
            assertEquals(0, r.code(), String.join(" ", args) + ": " + r.err());
            assertEquals(run("help").out(), r.out());
        }
    }

    @Test
    void mistypedCommandsOptionsAndFilesSuggestTheIntendedOne() throws IOException {
        String hello = write("hello.al", "fn main() {\n    print(1);\n}\n").toString();
        String[][] cases = {
            {"unknown command `chek` (did you mean `alang check`?)", "chek", hello},
            {"unknown option --filtr (did you mean --filter?); see `alang help test`", "test", hello, "--filtr", "x"},
            {"unknown option --max-step (did you mean --max-steps?)", "run", hello, "--max-step", "9"},
            {"file not found: " + dir.resolve("hello") + " (did you mean " + hello + "?)", "run", dir.resolve("hello").toString()},
            {"file not found: " + dir.resolve("helo.al") + " (did you mean " + hello + "?)", "run", dir.resolve("helo.al").toString()},
            {dir + " is a directory; name a .al file, such as " + hello, "check", dir.toString()},
            {"missing source file; usage: alang check <file.al> [options]", "check"},
            {"--workers expects a whole number, found `four`", "serve", hello, "--workers", "four"},
            {"--min expects a percentage from 0 to 100, found `most`", "cover", hello, "--min", "most"},
        };
        for (String[] c : cases) {
            CliRun r = run(Arrays.copyOfRange(c, 1, c.length));
            assertEquals(2, r.code(), String.join(" ", c));
            assertTrue(r.err().startsWith("alang: " + c[0]), c[0] + "\n" + r.err());
        }
        // Nothing near enough: no guess.
        assertEquals("alang: unknown command `zzzzzz`; run `alang help` for the commands\n", run("zzzzzz").err());
    }

    @Test
    void usageErrorsAreJsonWhenTheOutputIs() throws IOException {
        // A missing file used to be reported as text on stderr even with --json, and by `call`.
        CliRun r = run("check", "missing.al", "--json");
        assertEquals(2, r.code(), r.err());
        assertEquals("{\"ok\": false, \"error\": \"file not found: missing.al\"}\n", r.out());
        assertEquals("", r.err());
        // An error found before --json is reached.
        r = run("run", "missing.al", "--max-steps", "many", "--json");
        assertEquals(2, r.code(), r.err());
        assertEquals("{\"ok\": false, \"error\": \"--max-steps expects a whole number, found `many`\"}\n", r.out());
        // `--filter --json` filters on the text "--json"; it does not ask for JSON.
        r = run("test", "missing.al", "--filter", "--json");
        assertEquals(2, r.code());
        assertEquals("alang: file not found: missing.al\n", r.err());
        r = run("call", "missing.al", "f");
        assertEquals(2, r.code(), r.err());
        assertEquals("{\"ok\": false, \"error\": {\"code\": \"usage_error\", \"message\": \"file not found: missing.al\"}}\n", r.out());
        assertEquals("", r.err());
    }

    @Test
    void theCallsShownInTheExamplesReadmeAreCurrent() {
        // Each `bin/alang call` line there is followed by its output as a `# ` comment. Nothing checked them, so
        // the step count of fit_line stayed 49 after a fix made it 68.
        String doc = Harness.read(Harness.ROOT.resolve("examples/README.md"));
        Matcher m = Pattern.compile("^bin/alang call (\\S+) (\\S+) '([^']*)'\\n# (.*)$", Pattern.MULTILINE).matcher(doc);
        int calls = 0;
        while (m.find()) {
            CliRun r = run("call", Harness.ROOT.resolve(m.group(1)).toString(), m.group(2), m.group(3));
            assertEquals(m.group(4) + "\n", r.out(), "examples/README.md: the output shown for " + m.group(1) + " " + m.group(2));
            calls++;
        }
        assertTrue(calls >= 5, "expected the `bin/alang call` lines of examples/README.md");
    }

    @Test
    void sourceFilesThatAreNotUtf8SayWhere() throws IOException {
        // Files.readString only said "cannot read bad.al: Input length = 1".
        Path p = dir.resolve("bad.al");
        Files.write(p, new byte[] {'f', 'n', ' ', 'm', (byte) 0xE9, '(', ')', ' ', '{', '}', '\n'});
        CliRun r = run("check", p.toString());
        assertEquals(2, r.code(), r.err());
        assertEquals("alang: " + p + " is not UTF-8 text (byte 0xe9 at offset 4); save it as UTF-8\n", r.err());
        // A sequence cut off by the end of the file.
        Files.write(p, new byte[] {'/', '/', ' ', (byte) 0xC3});
        r = run("check", p.toString(), "--json");
        assertEquals(2, r.code(), r.err());
        assertEquals(Json.write(Json.obj("ok", false, "error", p + " is not UTF-8 text (byte 0xc3 at offset 3); save it as UTF-8"))
            + "\n", r.out());
    }

    @Test
    void compileErrorsInToolCommandsAreReportedAsJson() throws IOException {
        Path bad = write("bad.al", "tool fn f() -> i64 {\n    return true;\n}\n");
        // `call` used to report them with the code "E".
        CliRun r = run("call", bad.toString(), "f");
        assertEquals(1, r.code(), r.err());
        assertTrue(r.out().startsWith("{\"ok\": false, \"error\": {\"code\": \"compile_error\", "), r.out());
        r = run("tools", bad.toString(), "--json");
        assertEquals(1, r.code(), r.err());
        Map<?, ?> j = (Map<?, ?>) Json.parse(r.out());
        assertEquals(false, j.get("ok"));
        assertEquals(1, ((List<?>) j.get("diagnostics")).size(), r.out());
        assertEquals("", r.err());
        r = run("tools", bad.toString());
        assertEquals(1, r.code());
        assertTrue(r.err().startsWith("error[E0201]: "), r.err());
    }

    @Test
    void aFilterThatMatchesNoTestFails() throws IOException {
        // It used to run no test and exit 0, so a typo in the filter passed.
        Path p = write("t.al", "test \"adds\" {\n    assert 1 + 1 == 2;\n}\n\ntest \"subtracts\" {\n    assert 2 - 1 == 1;\n}\n");
        CliRun r = run("test", p.toString(), "--filter", "add");
        assertEquals(0, r.code(), r.err());
        assertTrue(r.out().endsWith("1 test(s): 1 passed, 0 failed\n"), r.out());
        r = run("test", p.toString(), "--filter", "ads");
        assertEquals(1, r.code(), r.out());
        assertEquals("alang: no test name contains \"ads\"; the tests are \"adds\", \"subtracts\"\n", r.err());
        r = run("test", p.toString(), "--filter", "ads", "--json");
        assertEquals(1, r.code(), r.err());
        Map<?, ?> j = (Map<?, ?>) Json.parse(r.out());
        assertEquals(false, j.get("ok"));
        assertEquals("no test name contains \"ads\"; the tests are \"adds\", \"subtracts\"", j.get("error"));
        assertEquals(List.of(), j.get("tests"));
        Path none = write("none.al", "fn main() {\n    print(1);\n}\n");
        r = run("test", none.toString(), "--filter", "x");
        assertEquals(1, r.code(), r.out());
        assertEquals("alang: no test name contains \"x\"; " + none + " has no tests\n", r.err());
        // Without a filter, a file without tests still passes.
        assertEquals(0, run("test", none.toString()).code());
    }

    @Test
    void aTestThatExpectsATrapFailsWithoutItOrWithAnother() throws IOException {
        Path p = write("t.al", """
            fn half(x: i64) -> i64
                requires x % 2 == 0
            {
                return x / 2;
            }

            test "odd" traps R0006 {
                half(3);
            }

            test "even" traps R0006 {
                half(4);
            }

            test "full" traps R0006 with ones = one {
                var xs: list[i64; 1] = ones();
                push(mut xs, 2);
            }

            fn one() -> list[i64; 1] {
                return [1];
            }

            /// Known only when the test runs, which binds it: otherwise the checker would find the trap (E0901).
            host fn ones() -> list[i64; 1];
            """);
        CliRun r = run("test", p.toString());
        assertEquals(1, r.code(), r.err());
        assertEquals("test \"odd\" ... ok\ntest \"even\" ... FAILED\ntest \"full\" ... FAILED\n\n3 test(s): 1 passed, 2 failed\n", r.out());
        // No warning that the result of half(3) is unused, or that xs is changed but never read: they are there to trap.
        assertFalse(r.err().contains("warning"), r.err());
        assertTrue(r.err().contains("  trap[R0005]: expected trap R0006 (precondition failed), but the test ran to its end "
            + "without a trap\n    --> " + p + ":11:19\n"), r.err());
        assertTrue(r.err().contains("  trap[R0005]: expected trap R0006 (precondition failed), but got R0004 (capacity "
            + "exceeded): push to a full list (capacity 1)\n    --> " + p + ":17:5\n"), r.err());
        r = run("test", p.toString(), "--json");
        Map<?, ?> j = (Map<?, ?>) Json.parse(r.out());
        List<?> tests = (List<?>) j.get("tests");
        assertEquals(3, tests.size());
        Map<?, ?> odd = (Map<?, ?>) tests.get(0);
        assertEquals(true, odd.get("ok"));
        assertEquals("R0006", odd.get("traps"));
        assertEquals(null, odd.get("trap"));
        Map<?, ?> even = (Map<?, ?>) ((Map<?, ?>) tests.get(1)).get("trap");
        assertEquals("R0005", even.get("code"));
        assertEquals(java.math.BigInteger.valueOf(11), even.get("line"));
    }

    @Test
    void failingTestOutputKeepsBlankLines() throws IOException {
        // Blank lines used to be dropped from the output shown for a failing test.
        Path p = write("t.al", "test \"prints\" with answer = no {\n    print(\"a\\n\\nb\");\n    print(\"\\n\");\n    assert answer();\n}\n\n"
            + "fn no() -> bool {\n    return false;\n}\n\nhost fn answer() -> bool;\n");
        CliRun r = run("test", p.toString());
        assertEquals(1, r.code(), r.out());
        assertTrue(r.err().startsWith("  output:\n    a\n\n    b\n\n\n  trap[R0005]: "), r.err());
    }

    @Test
    void trapMessagesKeepTheirBytes() throws IOException {
        // The 0xff byte of the panic message used to come out as U+FFFD (ef bf bd), where the C backend
        // writes the byte itself; `alang run` and `alang test` now write it as it is.
        Path p = write("bytes.al", """
            fn main() {
                var s: str[4] = "x";
                push(mut s, 0xff);
                panic(s);
            }

            test "bytes" {
                main();
            }
            """);
        byte[] expected = "trap[R0010]: panic: x\u00ff\n".getBytes(StandardCharsets.ISO_8859_1);
        for (String cmd : List.of("run", "test")) {
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            int code = new Main(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8)).run(new String[] {cmd, p.toString()});
            assertEquals(1, code, cmd);
            String text = new String(err.toByteArray(), StandardCharsets.ISO_8859_1);
            String want = new String(expected, StandardCharsets.ISO_8859_1);
            assertTrue(text.contains(cmd.equals("run") ? want : "  " + want), cmd + ": " + text);
        }
    }

    @Test
    void trapsQuoteTheSourceByColumn() throws IOException {
        // Columns count code points, but the source text was cut by UTF-16 chars: after the emoji (two
        // chars, one column) the assert was quoted as " n ==  ", and the caret ignored the tab.
        Path p = write("emoji.al", "fn main(input: str[1]) {\n\tlet s: str[8] = concat(\"\uD83D\uDE00\", input); assert len(s) == 3;\n}\n");
        CliRun r = CliRun.withInput("", "run", p.toString());
        assertEquals(1, r.code(), r.out());
        assertTrue(r.err().startsWith("trap[R0005]: assertion failed: len(s) == 3 (left: 4, right: 3)\n"
            + " --> " + p + ":2:38\n  |\n2 | \tlet s: str[8] = concat(\"\uD83D\uDE00\", input); assert len(s) == 3;\n"
            + "  | \t" + " ".repeat(36) + "^".repeat(19) + "\n"), r.err());
    }

    @Test
    void theStepBudgetStopsAProgramAfterExactlyThatManySteps() throws IOException {
        // Only the interpreter counts steps, so R0011 cannot be a tests/run case, which the C backend runs too.
        Path p = write("spin.al", """
            /// Counts up until the step budget stops it.
            tool fn spin(rounds: i64) -> i64 {
                var i: i64 = 0;
                while i >= 0 limit rounds {
                    print(i);
                    i += 1;
                }
                return i;
            }

            // The input (none) and a host fn decide how far it counts: known, every call would trap (E0901).
            fn main(input: str[1]) {
                let n: i64 = spin(1000 + len(input));
                print(n);
            }

            fn thousand() -> i64 {
                return 1000;
            }

            host fn rounds() -> i64;

            test "spins" with rounds = thousand {
                assert spin(rounds()) > 0;
            }
            """);
        // A while costs one step, and one more per iteration; writing a number as text costs a step too. Steps:
        // main's let (1), spin's var (2) and while (3), then iteration, print, its number, += (4-7, 8-11): the
        // second += is step 11.
        CliRun r = CliRun.withInput("", "run", p.toString(), "--max-steps", "10");
        assertEquals(1, r.code(), r.err());
        assertEquals("0\n1\n", r.out());
        assertTrue(r.err().startsWith("trap[R0011]: step budget of 10 steps exhausted\n --> " + p + ":6:9\n"), r.err());
        assertEquals(r, CliRun.withInput("", "run", p.toString(), "--max-steps", "10"), "the same budget stops at the same statement");

        r = run("test", p.toString(), "--max-steps", "10");
        assertEquals(1, r.code(), r.out());
        assertTrue(r.err().contains("  trap[R0011]: step budget of 10 steps exhausted\n"), r.err());

        // A tool call has no main, so its count is one step ahead: the second += is step 10, the third iteration 11.
        r = run("call", p.toString(), "spin", "{\"rounds\": 1000}", "--max-steps", "10");
        assertEquals(1, r.code(), r.out());
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) ((Map<String, Object>) Json.parse(r.out())).get("error");
        assertEquals("R0011", error.get("code"));
        assertEquals("step budget of 10 steps exhausted", error.get("message"));
        assertEquals(BigInteger.valueOf(4), error.get("line"));
        assertTrue(r.out().endsWith("\"stdout\": \"0\\n1\\n\", \"steps\": 11}\n"), r.out());

        // 0 turns the budget off, so the loop runs into its own limit instead.
        r = CliRun.withInput("", "run", p.toString(), "--max-steps", "0");
        assertEquals(1, r.code(), r.err());
        assertTrue(r.err().startsWith("trap[R0008]: "), r.err());
        // Steps are still counted without a budget: `run --json` used to report 0 for any program.
        Path count = write("count.al", "fn main() {\n    var t: i64 = 0;\n    for i in 0..10 {\n        t += i;\n    }\n}\n");
        String counted = run("run", count.toString(), "--json").out();
        assertTrue(counted.endsWith("\"steps\": 22}\n"), counted);
        assertEquals(counted, run("run", count.toString(), "--json", "--max-steps", "0").out());

        // Without --max-steps the documented default applies. Each iteration moves 99 999 elements, about 780
        // steps, so the 100 million take a second, however the JVM compiles the interpreter: an empty loop
        // takes as long only with its optimizing compiler, and ten times longer under mutation testing.
        Path forever = write("forever.al", """
            fn main() {
                var xs: list[i64; 100000] = [0; 99999];
                while len(xs) > 0 limit 1000000000 {
                    insert(mut xs, 0, 1);
                    let last: i64 = pop(mut xs);
                    xs[0] = last;
                }
            }
            """);
        r = run("run", forever.toString());
        assertEquals(1, r.code(), r.err());
        assertTrue(r.err().startsWith("trap[R0011]: step budget of 100000000 steps exhausted\n"), r.err());
    }

    @Test
    void absOfTheMinimumNamesAbs() throws IOException {
        // The trap used to blame `-`, which the program does not contain.
        // The input (none) decides x, so that the checker leaves the trap to the run.
        Path p = write("abs.al", "fn main(input: str[1]) {\n    let x: i64 = i64.MIN + len(input);\n    print(abs(x));\n}\n");
        CliRun r = CliRun.withInput("", "run", p.toString());
        assertEquals(1, r.code(), r.out());
        assertTrue(r.err().startsWith("trap[R0001]: integer overflow: result of `abs` does not fit in i64\n"), r.err());
    }

    @Test
    void capturedOutputIsCapped() throws IOException {
        // A 4000-byte line printed 1000 times, 4 MB in all: `call` keeps the first MiB and says so.
        // The step budget bounds how often a program prints, not how much, and a million lines used to
        // exhaust the JVM's memory.
        Path p = write("spam.al", """
            tool fn spam(n: i64) -> i64 {
                var line: str[4000] = "";
                for i in 0..4000 {
                    push(mut line, 'x');
                }
                for i in 0..n {
                    print(line);
                }
                return n;
            }

            fn thousand() -> i64 {
                return 1000;
            }

            /// Known only when the test runs: otherwise the checker would find that the assert fails (E0901).
            host fn lines() -> i64;

            test "prints, then fails" with lines = thousand {
                let n: i64 = spam(lines());
                assert n == 0;
            }
            """);
        CliRun r = run("call", p.toString(), "spam", "{\"n\": 1000}");
        assertEquals(0, r.code(), r.err());
        Map<?, ?> j = (Map<?, ?>) Json.parse(r.out());
        assertEquals(true, j.get("ok"));
        assertEquals(Main.MAX_CAPTURED_OUTPUT, ((String) j.get("stdout")).length());
        assertEquals(true, j.get("stdout_truncated"));
        assertEquals(BigInteger.valueOf(4_001_000), j.get("stdout_bytes"));

        r = run("call", p.toString(), "spam", "{\"n\": 2}");
        assertFalse(r.out().contains("stdout_truncated"), r.out());

        r = run("test", p.toString());
        assertEquals(1, r.code());
        assertTrue(r.err().contains("    output truncated: the program printed 4001000 bytes, only the first 1048576 are kept"),
            r.err().substring(Math.max(0, r.err().length() - 2000)));
    }

    @Test
    void testOutputKeepsCarriageReturnsInTrapMessages() throws IOException {
        // The trap is indented line by line, and only '\n' ends a line: String.indent also broke lines at the
        // '\r' of a str value, so `alang test` showed a message that `alang run` does not.
        Path p = write("cr.al", """
            test "cr" {
                panic("a\\rb");
            }
            """);
        CliRun r = run("test", p.toString());
        assertEquals(1, r.code());
        assertTrue(r.err().contains("  trap[R0010]: panic: a\rb\n"), r.err());
    }

    @Test
    void aTestWithPrintsComparesItsWholeOutput() throws IOException {
        Path p = write("prints.al", """
            fn greet(name: str[16]) {
                print("hello, ", name);
            }

            test "same" prints "hello, ann\\n" {
                greet("ann");
            }

            test "lines" prints \"""
                hello, a
                hello, b
                \""" {
                greet("a");
                greet("b");
            }

            test "after its trap" traps R0010 prints "hello, x\\n" {
                greet("x");
                panic("stop");
            }

            test "different" prints "hello, bob\\n" {
                greet("ann");
                greet("cy");
            }

            test "too short" prints "hello, a\\nhello, b\\n" {
                greet("a");
            }
            """);
        CliRun r = run("test", p.toString());
        assertEquals(1, r.code(), r.err());
        assertTrue(r.out().contains("test \"same\" ... ok\ntest \"lines\" ... ok\ntest \"after its trap\" ... ok\n"), r.out());
        assertTrue(r.err().contains("trap[R0005]: the test printed 21 byte(s), not what `prints` expects: line 1 is "
            + "\"hello, ann\\n\", expected \"hello, bob\\n\"\n"), r.err());
        assertTrue(r.err().contains("line 2 is missing, expected \"hello, b\\n\""), r.err());
        assertTrue(r.out().contains("5 test(s): 3 passed, 2 failed"), r.out());
    }

    @Test
    void docListsToolsFirstWithTheirCommentsAndContracts() throws IOException {
        Path p = write("lib.al", """
            /// A point on the grid.
            struct Point {
                /// Across, from the left.
                x: i64,
                y: i64 = 0,
            }

            const LIMIT: i64 = 10;

            /// Moves a point right by `by` | wraps nothing.
            fn shift(p: Point, by: i64 = 1) -> Point {
                return Point(..p, x: p.x + by);
            }

            /// The price of an item.
            host fn price(sku: str[16]) -> i64;

            /// The total of a few items.
            tool fn total(
                /// Item codes.
                skus: list[str[16]; 4],
            ) -> i64
                requires len(skus) > 0
            {
                var t: i64 = 0;
                for s in skus {
                    t += price(s);
                }
                return t;
            }

            test "unlisted" {
                assert shift(Point(x: 1)).x == 2;
            }
            """);
        CliRun r = run("doc", p.toString());
        assertEquals(0, r.code(), r.err());
        String md = r.out();
        assertTrue(md.startsWith("# lib.al\n\n## Tools\n\n### total\n\n```alang\ntool fn total(skus: list[str[16]; 4]) -> i64\n```\n"), md);
        assertTrue(md.contains("| `skus` | `list[str[16]; 4]` | Item codes. |"), md);
        assertTrue(md.contains("- requires `len(skus) > 0`\n- asks the host: price\n"), md);
        assertTrue(md.contains("fn shift(p: Point, by: i64 = 1) -> Point"), md);
        assertTrue(md.contains("Moves a point right by `by` | wraps nothing."), md);
        assertTrue(md.contains("| `x` | `i64` | Across, from the left. |\n| `y` | `i64 = 0` |  |"), md);
        assertTrue(md.contains("## Host functions\n\n### price"), md);
        assertTrue(md.contains("const LIMIT: i64 = 10"), md);
        assertFalse(md.contains("unlisted"), md);
        assertTrue(md.indexOf("## Tools") < md.indexOf("## Functions") && md.indexOf("## Structs") < md.indexOf("## Constants"), md);

        CliRun j = run("doc", p.toString(), "--json");
        Map<?, ?> report = (Map<?, ?>) Json.parse(j.out());
        assertEquals(true, report.get("ok"));
        Map<?, ?> first = (Map<?, ?>) ((List<?>) report.get("items")).get(0);
        assertEquals("tool", first.get("kind"));
        assertEquals("total", first.get("name"));

        Path md2 = dir.resolve("API.md");
        assertEquals(0, run("doc", p.toString(), "-o", md2.toString()).code());
        assertEquals(md, Files.readString(md2));
    }

    @Test
    void coverReportsTheStatementsAndBlocksTheTestsRun() throws IOException {
        Path p = write("cov.al", """
            fn sign_of(x: i64) -> i64 {
                if x > 0 {
                    return 1;
                } else if x < 0 {
                    return -1;
                }
                return 0;
            }

            fn first_even(xs: list[i64; _]) -> i64 {
                let i: i64 = for x in xs {
                    if x % 2 == 0 {
                        break x;
                    }
                } else -1;
                return i;
            }

            test "positive" {
                assert sign_of(5) == 1;
            }

            test "zero" {
                assert sign_of(0) == 0;
            }
            """);
        CliRun r = run("cover", p.toString());
        assertEquals(0, r.code(), r.err());
        // sign_of: 3 of its 4 statements run; first_even: none of its 4. Blocks: the if's two branches, and the loop's
        // body and its if's: one of four.
        assertTrue(r.out().startsWith(p + ": 3 of 8 statements (37.5%), 1 of 4 blocks\n  not run: lines 5, 11-13, 16\n"),
            r.out());
        assertTrue(r.out().contains("total: 3 of 8 statements (37.5%), from 2 test(s)"), r.out());

        r = run("cover", p.toString(), "--filter", "zero", "--min", "50", "--json");
        assertEquals(1, r.code(), r.out());
        Map<?, ?> j = (Map<?, ?>) Json.parse(r.out());
        assertEquals(false, j.get("ok"));
        assertEquals(2, ((Number) j.get("statements_run")).intValue());
        assertEquals(25.0, ((Number) j.get("percent")).doubleValue());
        List<Integer> missed = new ArrayList<>();
        for (Object l : (List<?>) ((Map<?, ?>) ((List<?>) j.get("files")).get(0)).get("lines_not_run")) missed.add(((Number) l).intValue());
        assertEquals(List.of(3, 5, 11, 12, 13, 16), missed);
        assertEquals(2, run("cover", p.toString(), "--min", "101").code());
    }

    @Test
    void profileChargesEachStepToOneFunction() throws IOException {
        Path p = write("prof.al", """
            host fn price(sku: str[8]) -> i64;

            fn three(sku: str[8]) -> i64 {
                return 3;
            }

            fn square(x: i64) -> i64 {
                return x * x;
            }

            fn sum_squares(n: i64) -> i64 {
                var t: i64 = 0;
                for i in 0..n {
                    t += square(i);
                }
                return t;
            }

            tool fn cost(n: i64) -> i64
                requires n >= 0 and n <= 100
            {
                return sum_squares(n) + price("tea");
            }

            fn main() {
                print(sum_squares(5));
            }

            test "cost" with price = three {
                assert cost(3) == 8;
            }
            """);
        CliRun r = run("profile", p.toString(), "--test", "cost", "--json");
        assertEquals(0, r.code(), r.out());
        Map<?, ?> j = (Map<?, ?>) Json.parse(r.out());
        long steps = ((Number) j.get("steps")).longValue();
        long self = 0;
        Map<String, Map<?, ?>> byName = new HashMap<>();
        for (Object o : (List<?>) j.get("functions")) {
            Map<?, ?> row = (Map<?, ?>) o;
            byName.put((String) row.get("function"), row);
            self += ((Number) row.get("self")).longValue();
        }
        // Every step is some function's own; the test's steps in all are the run's.
        assertEquals(steps, self);
        assertEquals(steps, ((Number) byName.get("test \"cost\"").get("total")).longValue());
        assertEquals(3, ((Number) byName.get("fn square").get("calls")).intValue());
        // The host fn's frame runs no statement, and the function the test binds it to runs inside it.
        assertEquals(1, ((Number) byName.get("fn price").get("calls")).intValue());
        assertEquals(1, ((Number) byName.get("fn three").get("calls")).intValue());

        r = run("profile", p.toString());
        assertEquals(0, r.code(), r.err());
        assertTrue(r.out().startsWith("fn main: "), r.out());
        assertTrue(r.out().contains("      5  fn square\n"), r.out());
        assertEquals("30\n", r.err());

        r = run("profile", p.toString(), "--call", "cost", "{\"n\": 2}");
        assertEquals(1, r.code());
        assertTrue(r.out().contains(", stopped by trap R0015"), r.out());
        assertEquals(2, run("profile", p.toString(), "--test", "cost", "--call", "cost").code());
    }

    @Test
    void truncatedOutputNeverEndsInHalfACharacter() {
        // "a", "é" and "€" are 1, 2 and 3 bytes long; a cap that cuts a character drops all of it.
        byte[] text = "a\u00e9\u20ac".getBytes(StandardCharsets.UTF_8);
        String[] expected = {"", "a", "a", "a\u00e9", "a\u00e9", "a\u00e9", "a\u00e9\u20ac"};
        for (int cap = 0; cap <= text.length; cap++) {
            CappedOutput o = new CappedOutput(cap);
            o.write(text, 0, 1);
            o.write(text, 1, text.length - 1);
            assertEquals(expected[cap], o.text(), "cap " + cap);
            assertEquals(cap < text.length, o.truncated(), "cap " + cap);
            assertEquals(text.length, o.total());
        }
    }

    @Test
    void longPrintsAreWrittenWhole() throws IOException {
        // print() streams through an 8 KB buffer instead of building each line in memory first.
        Path p = write("long.al", """
            fn main() {
                var xs: list[i64; 3000] = [];
                for i in 0..3000 {
                    push(mut xs, i * 1000003);
                }
                print("xs = ", xs, ".");
                print("next");
            }
            """);
        StringBuilder expected = new StringBuilder("xs = [");
        for (long i = 0; i < 3000; i++) expected.append(i == 0 ? "" : ", ").append(i * 1000003);
        expected.append("].\nnext\n");
        CliRun r = run("run", p.toString());
        assertEquals(0, r.code(), r.err());
        assertEquals(expected.toString(), r.out());
    }

    @Test
    void fuzzFindsATrapTheTestsMiss() throws IOException {
        // The test passes, but a text of more than 8 different words fills the list: the trap the tool's
        // callers would hit with input its schema accepts.
        Path p = write("count.al", """
            struct Count {
                word: str[16],
                n: i64,
            }

            /// Counts each word.
            tool fn counts(text: str[256]) -> list[Count; 8] {
                var out: list[Count; 8] = [];
                for w in words(text) {
                    if len(w) > 16 {
                        continue;
                    }
                    var found: bool = false;
                    for i in 0..len(out) {
                        if out[i].word == w {
                            out[i].n += 1;
                            found = true;
                        }
                    }
                    if not found {
                        push(mut out, Count(word: str[16](w), n: 1));
                    }
                }
                return out;
            }

            test "counts" {
                assert len(counts("a b a")) == 2;
            }
            """);
        CliRun r = run("fuzz", p.toString());
        assertEquals(1, r.code(), r.out() + r.err());
        assertTrue(r.out().startsWith("tool counts: "), r.out());
        assertTrue(r.out().contains("trap[R0004]: push to a full list (capacity 8)\n"), r.out());
        // The smallest text found that still fills the list: nine different words.
        assertTrue(r.out().contains("  = arguments: {\"text\": \"e f g h i l m n c\"}\n"), r.out());
        assertTrue(r.out().matches("(?s).*\nfuzz: 1 trap\\(s\\) in \\d+ call\\(s\\)\n"), r.out());

        CliRun j = run("fuzz", p.toString(), "--json");
        assertEquals(1, j.code());
        Map<?, ?> report = (Map<?, ?>) Json.parse(j.out());
        assertEquals(false, report.get("ok"));
        Map<?, ?> entry = (Map<?, ?>) ((List<?>) report.get("entries")).get(0);
        assertEquals("counts", entry.get("name"));
        assertEquals("tool", entry.get("kind"));
        Map<?, ?> trap = (Map<?, ?>) ((List<?>) entry.get("traps")).get(0);
        assertEquals("R0004", trap.get("code"));
        String text = (String) ((Map<?, ?>) trap.get("arguments")).get("text");
        assertEquals(9, text.split(" ").length, text);
    }

    @Test
    void fuzzIsGuidedByCoverageAndShrinksWhatTraps() throws IOException {
        // No value of the sweep holds a '{' and a '}', or a line that starts with '#' and holds '=': changes of the inputs
        // that reach new code find both, and each is reported with the smallest input found that traps there.
        Path p = write("guided.al", """
            /// Reads a template.
            tool fn render(text: str[64]) -> i64 {
                var n: i64 = 0;
                if contains(text, '{') {
                    n += 1;
                    if contains(text, '}') {
                        panic("a template");
                    }
                }
                return n;
            }

            fn main(input: str[128]) {
                var total: i64 = 0;
                for line in split(input, '\\n') {
                    if starts_with(line, "#") {
                        if contains(line, '=') {
                            total += i64(trim(str[64](line[1..])));
                        }
                    }
                }
                print(total);
            }
            """);
        CliRun r = run("fuzz", p.toString(), "--json");
        assertEquals(1, r.code(), r.out());
        Map<?, ?> report = (Map<?, ?>) Json.parse(r.out());
        List<?> entries = (List<?>) report.get("entries");
        Map<?, ?> render = (Map<?, ?>) ((Map<?, ?>) ((List<?>) ((Map<?, ?>) entries.get(0)).get("traps")).get(0)).get("arguments");
        String text = (String) render.get("text");
        assertTrue(text.equals("{}") || text.equals("}{"), text);
        Map<?, ?> main = (Map<?, ?>) ((List<?>) ((Map<?, ?>) entries.get(1)).get("traps")).get(0);
        assertEquals("R0009", main.get("code"));
        assertEquals("#=", main.get("input"));
        // The same on every run.
        assertEquals(r.out(), run("fuzz", p.toString(), "--json").out());
    }

    @Test
    void fuzzFindsAResultJsonCannotHold() throws IOException {
        // No call traps, but b = 0 gives NaN or an infinity, which `call` and `serve` refuse with bad_result.
        Path p = write("ratio.al", """
            /// The ratio of two amounts.
            tool fn ratio(a: f64, b: f64) -> f64 {
                return a / b;
            }

            /// The same, checked.
            tool fn safe_ratio(a: f64, b: f64) -> Option<f64> {
                if b == 0.0 or not is_finite(a / b) {
                    return Option.None;
                }
                return Option.Some(a / b);
            }
            """);
        CliRun r = run("fuzz", p.toString());
        assertEquals(1, r.code(), r.out() + r.err());
        assertTrue(r.out().matches("(?s)tool ratio: \\d+ call\\(s\\), 1 bad result\\(s\\)\n"
            + "bad_result: result: the f64 value nan has no JSON representation;.*"), r.out());
        assertTrue(r.out().contains("  = arguments: {\"a\": 0, \"b\": 0}\n"), r.out());
        assertTrue(r.out().contains("tool safe_ratio: "), r.out());
        assertTrue(r.out().matches("(?s).*tool safe_ratio: \\d+ call\\(s\\), no traps\n.*"), r.out());
        assertTrue(r.out().matches("(?s).*\nfuzz: 1 bad result\\(s\\) in \\d+ call\\(s\\)\n"), r.out());

        CliRun j = run("fuzz", p.toString(), "--json");
        assertEquals(1, j.code());
        Map<?, ?> report = (Map<?, ?>) Json.parse(j.out());
        assertEquals(false, report.get("ok"));
        Map<?, ?> entry = (Map<?, ?>) ((List<?>) report.get("entries")).get(0);
        assertEquals(List.of(), entry.get("traps"));
        Map<?, ?> bad = (Map<?, ?>) ((List<?>) entry.get("bad_results")).get(0);
        assertEquals("bad_result", bad.get("code"));
        assertEquals("{\"a\": 0, \"b\": 0}", Json.write(bad.get("arguments")));
        Map<?, ?> safe = (Map<?, ?>) ((List<?>) report.get("entries")).get(1);
        assertEquals(List.of(), safe.get("bad_results"));
    }

    @Test
    void fuzzLeavesOutTheToolsOwnPreconditionButNotANestedOne() throws IOException {
        Path p = write("pre.al", """
            fn halve(n: i64) -> i64
                requires n % 2 == 0
            {
                return n / 2;
            }

            /// Halves an even count of at most 100.
            tool fn half(n: i64) -> i64
                requires n >= 0 and n <= 100
            {
                return halve(n);
            }
            """);
        CliRun r = run("fuzz", p.toString(), "--json");
        assertEquals(1, r.code(), r.out());
        Map<?, ?> entry = (Map<?, ?>) ((List<?>) ((Map<?, ?>) Json.parse(r.out())).get("entries")).get(0);
        List<?> traps = (List<?>) entry.get("traps");
        assertEquals(1, traps.size(), r.out());
        Map<?, ?> trap = (Map<?, ?>) traps.get(0);
        assertEquals("R0006", trap.get("code"));
        assertEquals("precondition of `halve` failed: requires n % 2 == 0", trap.get("message"));
        // Only arguments within the tool's own bounds are tried.
        BigInteger n = (BigInteger) ((Map<?, ?>) trap.get("arguments")).get("n");
        assertTrue(n.signum() >= 0 && n.intValue() <= 100 && n.intValue() % 2 == 1, n.toString());
    }

    @Test
    void fuzzCallsAToolWhoseBoundsNoValueMeets() throws IOException {
        // Bounds that contradict each other, or lie outside the type, left no value to try, and fuzz crashed.
        Path p = write("never.al", """
            struct Window {
                lo: i64,
                hi: i64,
            }

            /// Never callable: no u8 is above 255.
            tool fn above(x: u8) -> u8
                requires x > 255
            {
                return x;
            }

            /// Never callable either, through a field.
            tool fn span(w: Window, n: i64) -> i64
                requires w.lo >= 10 and w.lo <= 5 and n >= 0
            {
                return w.hi - w.lo + n;
            }
            """);
        CliRun r = run("fuzz", p.toString());
        assertEquals(0, r.code(), r.out() + r.err());
        assertTrue(r.out().matches("tool above: \\d+ call\\(s\\), no traps\ntool span: \\d+ call\\(s\\), no traps\n"
            + "fuzz: no traps in \\d+ call\\(s\\)\n"), r.out());
    }

    @Test
    void fuzzFeedsInputToMainAndPassesARobustProgram() throws IOException {
        Path naive = write("naive.al", """
            fn main(input: str[512]) {
                for line in split(input, '\\n') {
                    var parts: list[str[16]; 2] = [];
                    let ok: bool = try_split(mut parts, line, ',');
                    if ok and len(parts) == 2 {
                        print(parts[0]);
                    }
                }
                let all: list[str[512]; 8] = split(input, '\\n');
                print(len(all));
            }
            """);
        CliRun r = run("fuzz", naive.toString());
        assertEquals(1, r.code(), r.out() + r.err());
        assertTrue(r.out().startsWith("fn main: "), r.out());
        assertTrue(r.out().contains("trap[R0004]: split makes more than 8 pieces"), r.out());
        assertTrue(r.out().contains("  = input: \""), r.out());

        Path robust = write("robust.al", """
            fn main(input: str[512]) {
                var n: i64 = 0;
                for line in split(input, '\\n') {
                    var parts: list[str[16]; 2] = [];
                    let ok: bool = try_split(mut parts, line, ',');
                    if ok and len(parts) == 2 {
                        n += 1;
                    }
                }
                print(n);
            }
            """);
        CliRun ok = run("fuzz", robust.toString());
        assertEquals(0, ok.code(), ok.out() + ok.err());
        assertTrue(ok.out().matches("fn main: \\d+ call\\(s\\), no traps\nfuzz: no traps in \\d+ call\\(s\\)\n"), ok.out());

        Path none = write("none.al", "fn main() {\n    print(1);\n}\n");
        CliRun n = run("fuzz", none.toString());
        assertEquals(0, n.code());
        assertEquals("fuzz: " + none + " has no `tool fn` and no fn main(input: str[N]) to call\n", n.out());
    }

    /** Full arrays, lists, sets and maps of the largest numbers, and of the smallest: where sums and products overflow. */
    @Test
    void fuzzFillsCollectionsWithTheLargestAndSmallestNumbers() throws IOException {
        Path p = write("sums.al", """
            /// Adds the numbers.
            tool fn total(xs: [u64; 2]) -> u64 {
                var t: u64 = 0;
                for x in xs {
                    t += x;
                }
                return t;
            }

            /// Multiplies the numbers.
            tool fn multiplied(xs: list[i8; 2]) -> i8 {
                var t: i8 = 1;
                for x in xs {
                    t *= x;
                }
                return t;
            }

            /// Adds the different numbers.
            tool fn different(s: set[u32; 2]) -> u32 {
                var t: u32 = 0;
                for x in s {
                    t += x;
                }
                return t;
            }

            /// Adds the counts.
            tool fn counts(m: map[str[4], i64; 3]) -> i64 {
                var t: i64 = 0;
                for k, v in m {
                    t -= v;
                }
                return t;
            }
            """);
        CliRun r = run("fuzz", p.toString(), "--json");
        assertEquals(1, r.code(), r.out() + r.err());
        List<?> entries = (List<?>) ((Map<?, ?>) Json.parse(r.out())).get("entries");
        assertEquals(4, entries.size(), r.out());
        for (Object e : entries) {
            List<?> traps = (List<?>) ((Map<?, ?>) e).get("traps");
            assertEquals(1, traps.size(), r.out());
            assertEquals("R0001", ((Map<?, ?>) traps.get(0)).get("code"), r.out());
        }
    }

    @Test
    void depsListsLocksAndChecksPackages() throws IOException {
        Files.createDirectories(dir.resolve("vendor/text"));
        write("vendor/text/alang.json", "{\"name\": \"text\", \"version\": \"1.2.0\"}\n");
        write("vendor/text/fmt.al", "fn shout(s: str[32]) -> str[32] {\n    return to_upper(s);\n}\n");
        write("vendor/text/NOTES.md", "not part of the hash\n");
        write("alang.json", "{\"name\": \"app\", \"dependencies\": {\"text\": {\"path\": \"vendor/text\"}}}\n");
        Path prog = write("app.al", "import \"@text/fmt.al\" as text;\n\nfn main() {\n    print(text.shout(\"hi\"));\n}\n");

        CliRun unpinned = run("check", prog.toString());
        assertEquals(1, unpinned.code());
        assertTrue(unpinned.err().contains("error[E0706]: package `text` is not pinned in "), unpinned.err());

        CliRun listed = run("deps", prog.toString());
        assertEquals(1, listed.code(), listed.err());
        assertTrue(listed.out().contains("  text 1.2.0  ") && listed.out().contains("not pinned; run: alang deps "), listed.out());

        CliRun locked = run("deps", prog.toString(), "--lock");
        assertEquals(0, locked.code(), locked.out() + locked.err());
        String manifest = Files.readString(dir.resolve("alang.json"), StandardCharsets.UTF_8);
        Matcher sha = Pattern.compile("\"sha256\": \"([0-9a-f]{64})\"").matcher(manifest);
        assertTrue(sha.find(), manifest);
        assertTrue(manifest.startsWith("{\n  \"name\": \"app\",\n  \"dependencies\": {\n    \"text\": {\"path\": \"vendor/text\", "),
            manifest);

        CliRun ran = run("run", prog.toString());
        assertEquals(0, ran.code(), ran.err());
        assertEquals("HI\n", ran.out());

        // Files beside the code do not count; a CRLF checkout of the same code has the same hash.
        write("vendor/text/NOTES.md", "changed\n");
        write("vendor/text/fmt.al", "fn shout(s: str[32]) -> str[32] {\r\n    return to_upper(s);\r\n}\r\n");
        // Paths are shown with / on every OS.
        String base = dir.toString().replace(File.separatorChar, '/');
        assertEquals(Json.write(Json.obj("ok", true, "manifest", base + "/alang.json", "packages", List.of(Json.obj("name", "text",
                "path", base + "/vendor/text", "version", "1.2.0", "pinned", sha.group(1), "sha256", sha.group(1), "status", "ok")))) + "\n",
            run("deps", prog.toString(), "--json").out());

        write("vendor/text/fmt.al", "fn shout(s: str[32]) -> str[32] {\n    return to_lower(s);\n}\n");
        CliRun changed = run("check", prog.toString());
        assertEquals(1, changed.code());
        assertTrue(changed.err().contains("is not the one pinned in ") && changed.err().contains("its files have changed"), changed.err());
        assertEquals(1, run("deps", prog.toString()).code());
        assertEquals(0, run("deps", prog.toString(), "--lock").code());
        assertEquals("hi\n", run("run", prog.toString()).out());

        write("alang.json", "{\"dependencies\": {\"text\": {\"path\": \"vendor/text\", \"url\": \"x\"}}}\n");
        CliRun invalid = run("deps", prog.toString());
        assertEquals(1, invalid.code());
        assertTrue(invalid.err().startsWith("error[E0705]: invalid ") && invalid.err().contains("unknown key \"url\""), invalid.err());
    }

    @Test
    void depsWithoutAManifest() throws IOException {
        Path prog = write("solo.al", "fn main() { }\n");
        CliRun r = run("deps", prog.toString(), "--json");
        // A temporary directory has no alang.json above it, as long as the machine's / has none.
        if (Files.exists(Path.of("/alang.json"))) return;
        assertEquals(0, r.code(), r.err());
        assertEquals(oneLine("{\"ok\": true, \"manifest\": null, \"packages\": []}"), r.out());
    }

    @Test
    void fmtPrintsChecksAndWritesTheLayout() throws IOException {
        String messy = "fn main(){\nprint(1+2);\n}\n";
        String tidy = "fn main() {\n    print(1 + 2);\n}\n";
        Path p = write("messy.al", messy);

        CliRun printed = run("fmt", p.toString());
        assertEquals(0, printed.code(), printed.err());
        assertEquals(tidy, printed.out());
        assertEquals(messy, Files.readString(p, StandardCharsets.UTF_8), "printing changes nothing");

        CliRun checked = run("fmt", p.toString(), "--check");
        assertEquals(1, checked.code());
        assertTrue(checked.err().contains("is not formatted; run: alang fmt "), checked.err());

        CliRun written = run("fmt", p.toString(), "--write");
        assertEquals(0, written.code(), written.err());
        assertEquals(tidy, Files.readString(p, StandardCharsets.UTF_8));
        assertEquals(0, run("fmt", p.toString(), "--check").code());

        CliRun both = run("fmt", p.toString(), "--check", "--write");
        assertEquals(2, both.code());

        Path bad = write("bad.al", "fn main() {\n    let x: i64 = ;\n}\n");
        CliRun failed = run("fmt", bad.toString(), "--write");
        assertEquals(1, failed.code());
        assertTrue(failed.err().contains("fmt failed: 1 syntax error(s); nothing was changed"), failed.err());
        assertEquals("fn main() {\n    let x: i64 = ;\n}\n", Files.readString(bad, StandardCharsets.UTF_8));
    }

    @Test
    void fixAppliesEveryMechanicalFixRoundByRound() throws IOException {
        // The parser reports one syntax error at a time, so each round of checking finds the next to fix.
        String broken = """
            struct Point {
                x: i64,
                y: i64,
            }

            fn main() {
                var xs: list[i64; 4] = []
                let n = 2;
                xs.push(n);
                let p: Point = Point { x: 1, y: n };
                if len(xs) > 0 && p.x == 1 || n > 5 {
                    print(xs.length(), " ", True);
                }
            }
            """;
        String fixed = """
            struct Point {
                x: i64,
                y: i64,
            }

            fn main() {
                var xs: list[i64; 4] = [];
                let n: i64 = 2;
                push(mut xs, n);
                let p: Point = Point(x: 1, y: n);
                if (len(xs) > 0 and p.x == 1) or n > 5 {
                    print(len(xs), " ", true);
                }
            }
            """;
        Path p = write("broken.al", broken);
        CliRun checked = run("check", p.toString());
        assertTrue(checked.err().contains("  = fix: insert `;`\n"), checked.err());
        assertTrue(checked.err().endsWith("; `alang fix " + p + " --write` fixes the 1 marked `= fix:`\n"), checked.err());

        CliRun printed = run("fix", p.toString());
        assertEquals(0, printed.code(), printed.err());
        assertEquals(fixed, printed.out());
        assertEquals(broken, Files.readString(p, StandardCharsets.UTF_8), "printing changes nothing");
        assertTrue(printed.err().startsWith("fixed[E0001] " + p + ":7:29: insert `;`\n"), printed.err());
        // The type of `let n = 2;` is named once the program parses: by the checker, after the syntax errors.
        assertTrue(printed.err().contains("\nfixed[E0219] " + p + ":8:9: insert `: i64`\n"), printed.err());

        CliRun json = run("fix", p.toString(), "--json");
        Map<?, ?> j = (Map<?, ?>) Json.parse(json.out());
        assertEquals(true, j.get("ok"));
        assertEquals(fixed, j.get("source"));
        assertEquals(false, j.get("written"));
        List<?> done = (List<?>) j.get("fixed");
        assertEquals(9, done.size(), json.out());
        assertEquals("insert `;`", ((Map<?, ?>) done.get(0)).get("description"));
        assertEquals(List.of(Json.obj("line", java.math.BigInteger.valueOf(7), "column", java.math.BigInteger.valueOf(30),
            "length", java.math.BigInteger.ZERO, "replacement", ";")), ((Map<?, ?>) done.get(0)).get("fix"));

        CliRun written = run("fix", p.toString(), "--write");
        assertEquals(0, written.code(), written.err());
        assertTrue(written.out().endsWith("wrote " + p + ": 9 fix(es)\n"), written.out());
        assertEquals(fixed, Files.readString(p, StandardCharsets.UTF_8));
        CliRun again = run("fix", p.toString(), "--write");
        assertEquals(p + ": nothing to fix\n", again.out());

        // What has no mechanical fix is reported, and fails.
        Path rest = write("rest.al", "fn main() {\n    let x: i64 = 1 &&& 2;\n}\n");
        CliRun left = run("fix", rest.toString(), "--write");
        assertEquals(1, left.code());
        assertTrue(left.err().contains("fix: 1 error(s) remain without a mechanical fix"), left.err());
    }
}
