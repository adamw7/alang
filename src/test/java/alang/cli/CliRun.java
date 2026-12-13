package alang.cli;

import java.io.*;
import java.nio.charset.StandardCharsets;

/** A run of the command line in this JVM, as the tests make one: its exit code and what it printed. */
record CliRun(int code, String out, String err) {
    /** Runs `alang args...`, reading the process's stdin. */
    static CliRun run(String... args) {
        return run(System.in, args);
    }

    /** Runs `alang args...` with {@code stdin} as its standard input. */
    static CliRun run(InputStream stdin, String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = new Main(new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8),
            stdin).run(args);
        return new CliRun(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    /** Runs `alang args...` with the text {@code stdin} as its standard input. */
    static CliRun withInput(String stdin, String... args) {
        return run(new ByteArrayInputStream(stdin.getBytes(StandardCharsets.UTF_8)), args);
    }
}
