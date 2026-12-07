package alang.it;

import static org.junit.jupiter.api.Assertions.*;

import alang.Harness;
import alang.util.Json;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * The packaged toolchain, target/alang.jar, run as `java -jar alang.jar ...` in a JVM of its own, the way a user, a
 * script or an agent harness runs it: nothing of the test's classpath reaches it, so a class or resource the
 * shaded jar leaves out fails here, though every in-process test passes.
 *
 * <p>Failsafe runs the *IntegrationTest classes after `package` and names the jar in the system property
 * {@code alang.jar}; from an IDE, run `mvn package` first.
 */
final class Alang {
    private Alang() {}

    /** The jar under test. */
    static final Path JAR = Path.of(System.getProperty("alang.jar", Harness.ROOT.resolve("target/alang.jar").toString()));

    /** How long one command may take; JVM start-up is most of it. */
    static final long COMMAND_SECONDS = 60;

    /** What a command did: its exit code, its stdout and its stderr. */
    record Result(int code, String out, String err) {
        /** The stdout as JSON. */
        Object json() {
            return Json.parse(out);
        }

        /** The stdout as one JSON object. */
        Map<?, ?> object() {
            return (Map<?, ?>) json();
        }

        /** Everything the command printed, for a failure message. */
        @Override
        public String toString() {
            return "exit " + code + "\n--- stdout:\n" + out + "\n--- stderr:\n" + err;
        }
    }

    /** A JSON number as a long: {@link Json#parse} reads integers as BigInteger. */
    static long num(Object n) {
        return ((Number) n).longValue();
    }

    /** A parsed JSON value written back as text, to compare with what is expected without caring about Java types. */
    static String text(Object json) {
        return Json.write(json);
    }

    /** The java launcher of this JVM. */
    static String java() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    /** `java -jar alang.jar ARGS`, started in {@code dir} with stdout, stderr and stdin as pipes. */
    static ProcessBuilder command(Path dir, String... args) {
        assertTrue(Files.isRegularFile(JAR), JAR + " does not exist: run `mvn verify`, or `mvn package` before running "
            + "an integration test on its own");
        List<String> command = new ArrayList<>(List.of(java(), "-jar", JAR.toString()));
        for (String a : args) command.add(WINDOWS ? windowsArgument(a) : a);
        ProcessBuilder pb = new ProcessBuilder(command).directory(dir.toFile());
        // The JVM announces these on stderr ("Picked up ..."), which the tests read.
        pb.environment().remove("JAVA_TOOL_OPTIONS");
        pb.environment().remove("_JAVA_OPTIONS");
        pb.environment().remove("JDK_JAVA_OPTIONS");
        return pb;
    }

    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");

    /**
     * An argument as the Windows command line must carry it. There a process gets one string, which the java
     * launcher splits by the Microsoft C runtime's rules, and ProcessBuilder puts quotes around an argument
     * with a space without escaping the quotes inside it: the JSON {"n": 1} would arrive as {n: 1}. So an
     * argument with a quote is quoted here, each quote escaped as \" and the backslashes before it doubled;
     * ProcessBuilder passes an argument that is quoted already unchanged.
     */
    static String windowsArgument(String a) {
        if (a.indexOf('"') < 0) return a;
        StringBuilder b = new StringBuilder("\"");
        int backslashes = 0;
        for (char c : a.toCharArray()) {
            if (c == '\\') {
                backslashes++;
                continue;
            }
            b.append("\\".repeat(c == '"' ? 2 * backslashes + 1 : backslashes)).append(c);
            backslashes = 0;
        }
        return b.append("\\".repeat(2 * backslashes)).append('"').toString();
    }

    /** Runs a command in {@code dir} with an empty stdin. */
    static Result run(Path dir, String... args) {
        return runWithInput(dir, new byte[0], args);
    }

    /** Runs a command in {@code dir} with {@code stdin} as its standard input, which then ends. */
    static Result runWithInput(Path dir, String stdin, String... args) {
        return runWithInput(dir, stdin.getBytes(StandardCharsets.UTF_8), args);
    }

    /** Runs a command in {@code dir} with {@code stdin} as its standard input, which then ends. */
    static Result runWithInput(Path dir, byte[] stdin, String... args) {
        try {
            return exec(command(dir, args), stdin);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Runs any process to its end: feeds it {@code stdin}, reads stdout and stderr at once (a process that fills
     * the pipe of one while the test waits on the other would never end), and kills it after
     * {@link #COMMAND_SECONDS}.
     */
    static Result exec(ProcessBuilder pb, byte[] stdin) throws IOException {
        Process p = pb.start();
        try (ExecutorService readers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> out = readers.submit(() -> new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            Future<String> err = readers.submit(() -> new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8));
            try (OutputStream in = p.getOutputStream()) {
                in.write(stdin);
            } catch (IOException e) {
                // The process ended, or closed its stdin, without reading all of it: its exit code tells.
            }
            assertTrue(p.waitFor(COMMAND_SECONDS, TimeUnit.SECONDS), () -> pb.command() + " did not end in " + COMMAND_SECONDS + " s");
            return new Result(p.exitValue(), out.get(COMMAND_SECONDS, TimeUnit.SECONDS), err.get(COMMAND_SECONDS, TimeUnit.SECONDS));
        } catch (InterruptedException | ExecutionException | TimeoutException e) {
            throw new AssertionError(pb.command() + ": " + e, e);
        } finally {
            p.destroyForcibly();
        }
    }

    /** Whether {@code program} runs here: `program ARG` starts and exits 0, as `cc --version` does. */
    static boolean available(String program, String arg) {
        try {
            Process p = new ProcessBuilder(program, arg).redirectErrorStream(true).start();
            try {
                p.getInputStream().transferTo(OutputStream.nullOutputStream());
                return p.waitFor(COMMAND_SECONDS, TimeUnit.SECONDS) && p.exitValue() == 0;
            } finally {
                p.destroyForcibly();
            }
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Writes {@code text} as UTF-8 to {@code dir/name}, creating its directories. */
    static Path write(Path dir, String name, String text) {
        try {
            Path p = dir.resolve(name);
            Files.createDirectories(p.getParent());
            Files.writeString(p, text, StandardCharsets.UTF_8);
            return p;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** {@code dir/name} as UTF-8 text. */
    static String read(Path dir, String name) {
        return Harness.read(dir.resolve(name));
    }
}
