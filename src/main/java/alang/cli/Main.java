package alang.cli;

import alang.ast.Ast.*;
import alang.check.*;
import alang.diag.*;
import alang.interp.*;
import alang.util.*;
import java.io.*;
import java.math.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** The `alang` command line tool. */
public final class Main {
    /**
     * The {@code <version>} in pom.xml, the one place to change it: the build copies it into
     * {@code alang/version.txt} (a filtered resource), so it is always the version being built.
     */
    public static final String VERSION = readVersion();

    private static String readVersion() {
        try (InputStream in = Main.class.getResourceAsStream("/alang/version.txt")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).strip();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** How much of a program's output `call`, `run --json` and `test` keep: 1 MiB. */
    static final int MAX_CAPTURED_OUTPUT = 1 << 20;

    private static final String USAGE = """
        ALang %s - an agent-first, heap-free programming language

        usage: alang <command> [options]

        commands:
          check <file.al>              type-check; report diagnostics, the static memory bound and the
                                       most steps a call of each tool (and main, and each test) can take
          run <file.al>                check, then run fn main(); a main(input: str[N]) gets all of stdin
          test <file.al>               check, then run every `test "..." { }` block
          cover <file.al>              run the tests and report which statements of the program's functions
                                       they run, and which blocks (branches, arms, loop bodies) they enter
          verify <file.al>             prove that the program's run-time checks never fail, for any input:
                                       overflow, division by zero, indexes, push, assert, every call's
                                       `requires` and every `ensures`; name each one not proved, with a
                                       counterexample
          tools <file.al>              print JSON tool definitions of all `tool fn` functions, with
                                       example arguments from the tests' calls
          call <file.al> <tool> [json] call a tool with a JSON object of arguments (`-`: read it from
                                       stdin; omitted: {}, for a tool without parameters)
          fuzz <file.al>               call every `tool fn`, and a fn main that takes input, with arguments
                                       at their limits (empty and full strs and lists of many shapes, the
                                       smallest and largest numbers), then with small changes of those
                                       that reached new code; report each trap and the smallest input
                                       found that hits it
          serve <file.al>              serve the `tool fn` functions to an agent host over MCP: JSON-RPC
                                       messages, one per line, on stdin and stdout, or over HTTP with
                                       --http; --watch serves each new version of the program's files
                                       once it compiles; it serves the skill skill://alang/SKILL.md, how
                                       to write ALang, and --skills serves Agent Skills of your own too
          build <file.al> [-o out.c]   compile to heap-free C99 (no malloc; stack and static data only)
          fmt <file.al>                print the file laid out the one way (indentation, spaces, blank
                                       lines; its line breaks and comments are kept); --write rewrites it,
                                       --check fails if it is not laid out so
          fix <file.al>                print the file with the fix of every diagnostic that has one (those
                                       marked `= fix:`), checking it again after each round; --write
                                       rewrites it
          debug <file.al> [json]       run fn main under a debugger that reads commands from stdin (`help`
                                       lists them): breakpoints, stepping, the stack and the variables,
                                       also where a trap happens; --test or --call debugs a test or a tool
          doc <file.al>                print the reference of the file's tools, functions, host fns, types and
                                       constants as Markdown, from their `///` comments and signatures
          deps <file.al>               list the packages the program's alang.json declares, with each one's
                                       version and whether its files match their pinned sha256; --lock
                                       pins each package to its files as they are now
          profile <file.al> [json]     run fn main (with stdin), or a test (--test) or tool call (--call), and
                                       show where its steps go: per function, its calls, its own steps and
                                       its steps with those of the functions it calls
          explain <CODE | builtin>     explain a diagnostic or trap code, e.g. E0201, or a builtin function,
                                       e.g. push (or --all, markdown)
          lsp                          serve the Language Server Protocol on stdin and stdout, for editors:
                                       diagnostics as you type, go to definition, find references, rename,
                                       hover and the outline
          grammar                      print the path of the ANTLR grammar, grammar/ALang.g4
          version                      print the version

        options (an option a command does not take is a usage error):
          --json             machine-readable output (check, run, test, cover, verify, tools, fuzz, fix,
                             deps, debug, doc, profile; call always prints JSON)
          --max-steps N      interpreter step budget: statements, and the data they go through (run, test,
                             cover, call, tools, fuzz, serve, debug, profile; default %d, 0 = unlimited)
          --timeout SECONDS  stop a tool call that runs longer, a backstop to the step budget (call, serve;
                             default %d, 0 = unlimited)
          --max-stack BYTES  memory budget: the worst-case stack of each entry point, and the
                             constants (check, run, test, cover, verify, tools, call, fuzz, serve, build,
                             fix, debug, doc, profile; default %d = 8 MiB, 0 = unlimited)
          --filter TEXT      only run tests whose name contains TEXT (test, cover)
          --min PERCENT      fail when the tests run less than PERCENT of the statements (cover)
          --memory           print the per-function memory table (check)
          --steps            print the per-function step bound table (check)
          -o FILE            output file (build, doc)
          --write            rewrite the file in place (fmt, fix)
          --check            report a file that is not formatted, and change nothing (fmt)
          --lock             write the sha256 of each package that is unpinned or changed into
                             alang.json (deps)
          --break LOC        a breakpoint before the first command: a line, file:line or a function (debug;
                             may be given more than once)
          --input FILE       the standard input of a fn main that takes it (debug; its own stdin is the commands)
          --test NAME        debug or profile the test whose name is, or contains, NAME (debug, profile)
          --call TOOL        debug or profile a call of tool fn TOOL, with the JSON arguments after the file
                             (debug, profile)
          --max-stops N      once the commands run out, show at most N more stops (debug; default %d)
          --watch            poll the program's files and serve each version that compiles, telling the
                             host when the tools change (serve)
          --workers N        tool calls that run at once (serve; default %d)
          --max-queued N     tool calls that may wait for a worker; more are refused as busy (serve;
                             default %d)
          --http [HOST:]PORT serve MCP's Streamable HTTP transport at http://HOST:PORT/mcp instead of
                             stdio, with GET /health and GET /metrics; stderr becomes a log of one JSON
                             object per line: each request, call and reload (serve; HOST defaults to
                             127.0.0.1)
          --token-file FILE  require `Authorization: Bearer <the file's first line>` on every HTTP request
                             but /health; needed to listen on anything but a loopback address, and
                             without it any process or user on this machine can call the tools (serve)
          --allow-origin O   accept HTTP requests from browser origin O, e.g. https://app.example.com
                             (serve; may be given more than once)
          --tls-cert FILE    serve HTTPS, TLS 1.3 or newer, at https://HOST:PORT/mcp with the PEM
                             certificate chain in FILE, the server's certificate first; the hybrid
                             post-quantum key exchange X25519MLKEM768 comes first where Java has it, as
                             from Java 27 (serve; with --tls-key)
          --tls-key FILE     the certificate's private key: PEM, unencrypted PKCS#8 (serve; with --tls-cert)
          --tls-pq-only      refuse a client that offers no post-quantum key exchange, and refuse to start
                             on a Java that has none (serve; with --tls-cert)
          --skills DIR       serve the Agent Skills in DIR (a skill, or directories of them, each with a
                             SKILL.md) by the MCP Skills extension: skills/list, skills/get, and their
                             files as skill:// resources (serve; may be given more than once)
          --no-alang-skill   leave out the built-in skill skill://alang/SKILL.md, the guide to writing,
                             checking, testing and serving ALang (AGENTS.md) with the spec and the error
                             catalog it links to, which serve serves unless told not to (serve)
          --hosts FILE       the commands that answer the program's `host fn` calls, as JSON: {"price":
                             {"command": ["python3", "price.py"], "timeout": 5}} ("*" for any other); each
                             call runs one with {"fn": ..., "args": {...}} on stdin and reads its JSON result
                             from stdout (run, call, serve, debug, profile)
          --replay FILE      answer `host fn` calls from a recording: the "host_calls" that `call` and
                             `run --json` report, in the same order (run, call, debug, profile)
          --approve NAMES    approve the calls of these host fns declared `confirm` (comma-separated, or
                             all) without asking; others are asked on the terminal, or declined (R0018)
                             where there is none (run, call, serve, debug, profile)

        `alang help <command>`, or `alang <command> --help`, shows one command and only the options it takes.

        exit codes: 0 success, 1 errors / traps / failed tests, 2 usage error
        """;

    /** What `alang` alone prints: each command in a line, where the usage takes some 200. */
    private static final String OVERVIEW = """
        ALang %s - an agent-first, heap-free programming language

        usage: alang <command> [options]

        write:
          check <file.al>               report errors and warnings, each with a hint
          fix <file.al> --write         apply every fix the diagnostics offer
          fmt <file.al> --write         lay the file out the one way
          explain <CODE | builtin>      explain a diagnostic, a trap or a builtin function

        run and test:
          run <file.al>                 run fn main()
          test <file.al>                run the test blocks
          debug <file.al>               step through a run, a test or a tool call
          cover <file.al>               show what the tests do not run
          fuzz <file.al>                look for arguments that make a tool trap
          verify <file.al>              prove that the run-time checks never fail
          profile <file.al>             show where the steps go

        use as a tool:
          tools <file.al>               print the JSON definitions of the tools
          call <file.al> <tool> [json]  call one tool
          serve <file.al>               serve the tools over MCP

        more:
          build <file.al> -o out.c      compile to C99
          doc <file.al>                 print the reference as Markdown
          deps <file.al>                list the packages, or pin them
          lsp                           the language server, for editors
          grammar                       where the grammar is
          version                       print the version

        `alang help <command>` shows one command and its options; `alang help` shows everything.
        """;

    /**
     * The options each command takes. Any other option is a usage error: ignoring it would hide the
     * mistake, e.g. `check -o out.c` writing no file.
     */
    static final Map<String, Set<String>> OPTIONS = Map.ofEntries(
        Map.entry("check", Set.of("--json", "--memory", "--steps", "--max-stack")),
        Map.entry("run", Set.of("--json", "--max-steps", "--max-stack", "--hosts", "--replay", "--approve")),
        Map.entry("test", Set.of("--json", "--filter", "--max-steps", "--max-stack")),
        Map.entry("cover", Set.of("--json", "--filter", "--max-steps", "--max-stack", "--min")),
        Map.entry("verify", Set.of("--json", "--max-stack")),
        Map.entry("tools", Set.of("--json", "--max-steps", "--max-stack")),
        Map.entry("call", Set.of("--json", "--max-steps", "--max-stack", "--timeout", "--hosts", "--replay", "--approve")),
        Map.entry("fuzz", Set.of("--json", "--max-steps", "--max-stack")),
        Map.entry("serve", Set.of("--max-steps", "--max-stack", "--timeout", "--watch", "--workers", "--max-queued",
            "--http", "--token-file", "--allow-origin", "--tls-cert", "--tls-key", "--tls-pq-only", "--hosts", "--approve", "--skills", "--no-alang-skill")),
        Map.entry("build", Set.of("-o", "--max-stack")),
        Map.entry("fmt", Set.of("--write", "--check")),
        Map.entry("fix", Set.of("--write", "--json", "--max-stack")),
        Map.entry("debug", Set.of("--json", "--max-steps", "--max-stack", "--break", "--input", "--test", "--call",
            "--max-stops", "--hosts", "--replay", "--approve")),
        Map.entry("deps", Set.of("--json", "--lock")),
        Map.entry("profile", Set.of("--json", "--max-steps", "--max-stack", "--test", "--call", "--hosts", "--replay", "--approve")),
        Map.entry("doc", Set.of("--json", "-o", "--max-stack")),
        Map.entry("explain", Set.of()),
        Map.entry("lsp", Set.of()),
        Map.entry("grammar", Set.of()),
        Map.entry("version", Set.of()),
        Map.entry("--version", Set.of()));

    /** The options that take a value, the next argument. */
    private static final Set<String> VALUE_OPTIONS = Set.of("--max-steps", "--max-stack", "--timeout", "--filter", "-o",
        "--break", "--input", "--test", "--call", "--max-stops", "--workers", "--max-queued", "--http", "--token-file",
        "--allow-origin", "--tls-cert", "--tls-key", "--hosts", "--replay", "--approve", "--skills", "--min");

    private static final Set<String> KNOWN_OPTIONS = OPTIONS.values().stream().flatMap(Set::stream)
        .collect(java.util.stream.Collectors.toUnmodifiableSet());

    final PrintStream out;
    final PrintStream err;
    final InputStream in;

    boolean json;
    private boolean memoryTable;
    private boolean stepsTable;
    boolean write;
    boolean checkOnly;
    boolean lock;
    boolean watch;
    long maxSteps = Interpreter.DEFAULT_MAX_STEPS;
    long maxStack = Checker.DEFAULT_MAX_STACK;
    long timeoutMillis = Watchdog.DEFAULT_MILLIS;
    String filter;
    Double minPercent;
    String output;
    final List<String> breaks = new ArrayList<>();
    String inputFile;
    String debugTest;
    String debugTool;
    int maxStops = DEFAULT_MAX_STOPS;
    int workers = McpServer.WORKERS;
    int maxQueued = McpServer.MAX_QUEUED;
    String http;
    String tokenFile;
    String tlsCert;
    String tlsKey;
    boolean tlsPqOnly;
    boolean noAlangSkill;
    String hostsFile;
    String replayFile;
    /** The host fns declared `confirm` whose calls --approve approves beforehand; "all" for every one. */
    final Set<String> approve = new HashSet<>();
    final List<String> allowOrigins = new ArrayList<>();
    final List<String> skillDirs = new ArrayList<>();

    /** How many stops `alang debug` shows once its commands have run out. */
    static final int DEFAULT_MAX_STOPS = 1000;
    final List<String> positional = new ArrayList<>();
    /** The command being run, for the messages that name its usage. */
    private String command = "";

    /** The commands, by family: each a file of its own that reads the options parsed here. */
    private final SourceCommands sources = new SourceCommands(this);
    private final TestCommands tests = new TestCommands(this);
    private final ToolCommands toolCommands = new ToolCommands(this);
    private final Explain explainer = new Explain(this);
    private final VerifyCommand verifier = new VerifyCommand(this);

    Main(PrintStream out, PrintStream err) {
        this(out, err, System.in);
    }

    Main(PrintStream out, PrintStream err, InputStream in) {
        this.out = out;
        this.err = err;
        this.in = in;
    }

    public static void main(String[] args) {
        PrintStream out = new PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), false, StandardCharsets.UTF_8);
        PrintStream err = new PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.err), true, StandardCharsets.UTF_8);
        int code = new Main(out, err).run(args);
        out.flush();
        System.exit(code);
    }

    int run(String[] args) {
        if (args.length == 0 || isHelp(args[0])) return help(args);
        String cmd = args[0];
        command = cmd;
        Set<String> accepted = OPTIONS.get(cmd);
        // `alang run --help` asks for help, wherever --help stands, except as an option's value.
        if (accepted != null && helpRequested(args)) {
            out.print(commandHelp(cmd));
            return 0;
        }
        // `call` reports every error as JSON; check, run, test and tools do when asked to with --json.
        boolean jsonErrors = cmd.equals("call") || (accepted != null && accepted.contains("--json") && jsonRequested(args));
        try {
            if (accepted == null) throw new UsageException(unknownCommand(cmd));
            readArguments(cmd, accepted, args);
            checkPositionals(cmd);
            return dispatch(cmd);
        } catch (UsageException e) {
            return usageError(cmd, jsonErrors, e.getMessage());
        }
    }

    /** `alang`: the overview; `alang help`: the whole usage; `alang help run`: that command alone, and the options it takes. */
    private int help(String[] args) {
        if (args.length == 0) {
            out.print(String.format(Locale.ROOT, OVERVIEW, VERSION));
            return 2;
        }
        if (args.length == 1) {
            out.print(usage());
            return 0;
        }
        boolean helpItself = isHelp(args[1]);
        if (!helpItself && !OPTIONS.containsKey(args[1])) return usageError("help", false, unknownCommand(args[1], "alang help "));
        if (args.length > 2) return usageError("help", false, "unexpected argument `" + args[2] + "` for `alang help`");
        // `alang help help`: the help of help is the whole usage.
        out.print(helpItself ? usage() : commandHelp(args[1]));
        return 0;
    }

    /** Reads the arguments after the command: each option into its field, the rest into {@link #positional}. */
    private void readArguments(String cmd, Set<String> accepted, String[] args) {
        for (int i = 1; i < args.length; i++) {
            String a = args[i];
            if (cmd.equals("explain") && (a.equals("--all") || a.equals("--markdown"))) {
                // The forms the usage shows; explain() also takes them without the dashes.
                positional.add(a);
            } else if (a.length() > 1 && a.startsWith("-")) {
                if (!accepted.contains(a)) {
                    throw new UsageException(KNOWN_OPTIONS.contains(a)
                        ? a + " does not apply to `alang " + cmd + "`; see `alang help " + helpName(cmd) + "`"
                        : unknownOption(a, cmd));
                }
                i = readOption(a, args, i);
            } else {
                positional.add(a);
            }
        }
    }

    /** Sets the field of option {@code a}, which is {@code args[i]}; returns the index of the last argument it took. */
    private int readOption(String a, String[] args, int i) {
        switch (a) {
            case "--json" -> json = true;
            case "--memory" -> memoryTable = true;
            case "--steps" -> stepsTable = true;
            case "--write" -> write = true;
            case "--check" -> checkOnly = true;
            case "--lock" -> lock = true;
            case "--watch" -> watch = true;
            case "--max-steps" -> maxSteps = nonNegative(next(args, ++i, a), a);
            case "--max-stack" -> maxStack = nonNegative(next(args, ++i, a), a);
            case "--timeout" -> timeoutMillis = millis(next(args, ++i, a), a);
            case "--filter" -> filter = next(args, ++i, a);
            case "--min" -> minPercent = percentage(next(args, ++i, a), a);
            case "-o" -> output = next(args, ++i, a);
            case "--break" -> breaks.add(next(args, ++i, a));
            case "--input" -> inputFile = next(args, ++i, a);
            case "--test" -> debugTest = next(args, ++i, a);
            case "--call" -> debugTool = next(args, ++i, a);
            case "--max-stops" -> maxStops = (int) Math.min(Integer.MAX_VALUE, nonNegative(next(args, ++i, a), a));
            case "--workers" -> workers = positiveInt(next(args, ++i, a), a);
            case "--max-queued" -> maxQueued = positiveInt(next(args, ++i, a), a);
            case "--http" -> http = next(args, ++i, a);
            case "--token-file" -> tokenFile = next(args, ++i, a);
            case "--allow-origin" -> allowOrigins.add(next(args, ++i, a));
            case "--tls-cert" -> tlsCert = next(args, ++i, a);
            case "--tls-key" -> tlsKey = next(args, ++i, a);
            case "--tls-pq-only" -> tlsPqOnly = true;
            case "--no-alang-skill" -> noAlangSkill = true;
            case "--hosts" -> hostsFile = next(args, ++i, a);
            case "--replay" -> replayFile = next(args, ++i, a);
            case "--approve" -> approve.addAll(List.of(next(args, ++i, a).split(",")));
            case "--skills" -> skillDirs.add(next(args, ++i, a));
            default -> throw new IllegalStateException(a);
        }
        return i;
    }

    /** Rejects positional arguments past those {@code cmd} takes, and any that the host locale garbled. */
    private void checkPositionals(String cmd) {
        // Arguments past these were dropped without a word.
        int most = maxPositional(cmd);
        if (positional.size() > most) {
            throw new UsageException("unexpected argument `" + positional.get(most) + "` for `alang " + cmd + "`; see `alang help "
                + helpName(cmd) + "`");
        }
        // A changed file name or filter would quietly open another file or match no test. The JSON
        // argument of `call` is checked by call() itself, which reports it as a JSON error.
        for (int i = 0; i < positional.size(); i++) {
            if (!(cmd.equals("call") && i == 2) && !((cmd.equals("debug") || cmd.equals("profile")) && i == 1)) {
                requireDecodable(positional.get(i));
            }
        }
        if (filter != null) requireDecodable(filter);
        if (output != null) requireDecodable(output);
    }

    /** Runs command {@code cmd}, its arguments read; returns the exit code. */
    private int dispatch(String cmd) {
        return switch (cmd) {
            case "check" -> check(file());
            case "run" -> runMain(file());
            case "test" -> tests.test(file());
            case "cover" -> tests.cover(file());
            case "verify" -> verifier.verify(file());
            case "tools" -> toolCommands.tools(file());
            case "call" -> toolCommands.call(file());
            case "fuzz" -> tests.fuzz(file());
            case "serve" -> toolCommands.serve(file());
            case "build" -> sources.build(file());
            case "fmt" -> sources.fmt(file());
            case "fix" -> sources.fix(file());
            case "debug" -> tests.debug(file());
            case "deps" -> sources.deps();
            case "profile" -> tests.profile(file());
            case "doc" -> sources.doc(file());
            case "explain" -> explainer.explain();
            case "lsp" -> lsp();
            case "grammar" -> {
                line(out, "grammar/ALang.g4 (ANTLR 4) in the ALang repository");
                yield 0;
            }
            case "version", "--version" -> {
                line(out, "alang " + VERSION);
                yield 0;
            }
            default -> throw new IllegalStateException(cmd);
        };
    }

    private static boolean isHelp(String arg) {
        return arg.equals("help") || arg.equals("--help") || arg.equals("-h");
    }

    /** Whether an argument after the command is --help or -h, an option's value skipped as in jsonRequested. */
    private static boolean helpRequested(String[] args) {
        for (int i = 1; i < args.length; i++) {
            if (args[i].equals("--help") || args[i].equals("-h")) return true;
            if (VALUE_OPTIONS.contains(args[i])) i++;
        }
        return false;
    }

    /** The usage, its defaults filled in. */
    static String usage() {
        return String.format(Locale.ROOT, USAGE, VERSION, Interpreter.DEFAULT_MAX_STEPS, Watchdog.DEFAULT_MILLIS / 1000,
            Checker.DEFAULT_MAX_STACK, DEFAULT_MAX_STOPS, McpServer.WORKERS, McpServer.MAX_QUEUED);
    }

    /** The name `alang help` knows a command by: `--version` is the command `version`. */
    private static String helpName(String cmd) {
        return cmd.equals("--version") ? "version" : cmd;
    }

    /** Where the description starts on a command's line of the usage, after its synopsis. */
    private static final int DESCRIPTION_COLUMN = 31;

    /**
     * The help of one command, cut from the usage so that it never says anything else: its synopsis and
     * description, then each option it takes, in the order the usage gives them, without the list of the
     * commands that take it.
     */
    static String commandHelp(String cmd) {
        String name = helpName(cmd);
        List<String> command = null;
        Map<String, List<String>> options = new LinkedHashMap<>();
        String section = "";
        List<String> entry = null;
        for (String line : usage().split("\n", -1)) {
            if (!line.startsWith("  ")) {
                section = line;
                entry = null;
            } else if (line.charAt(2) != ' ') {
                entry = new ArrayList<>(List.of(line));
                if (section.startsWith("commands")) {
                    if (line.substring(2).split(" ", 2)[0].equals(name)) command = entry;
                } else if (section.startsWith("options")) {
                    options.put(line.substring(2).split(" ", 2)[0], entry);
                }
            } else if (entry != null) {
                entry.add(line);
            }
        }
        if (command == null) throw new IllegalStateException("the usage does not describe `alang " + name + "`");
        String first = command.get(0);
        int split = Math.min(DESCRIPTION_COLUMN, first.length());
        StringBuilder sb = new StringBuilder("usage: alang ").append(first.substring(2, split).strip());
        Set<String> takes = OPTIONS.get(name);
        if (!takes.isEmpty()) sb.append(" [options]");
        sb.append("\n\n").append(first.substring(split).strip());
        for (String more : command.subList(1, command.size())) sb.append('\n').append(more.strip());
        sb.append('\n');
        if (!takes.isEmpty()) {
            sb.append("\noptions:\n");
            for (Map.Entry<String, List<String>> o : options.entrySet()) {
                if (!takes.contains(o.getKey())) continue;
                appendOption(sb, o.getValue());
            }
        }
        sb.append("\n`alang help` lists every command.\n");
        return sb.toString();
    }

    /** Where the description starts on an option's line of the usage, and the width its lines are kept to. */
    private static final int OPTION_COLUMN = 21;
    private static final int USAGE_WIDTH = 100;

    /** The end of an option's description: the commands that take it and, after a semicolon, a note such as its default. */
    private static final java.util.regex.Pattern TAKEN_BY =
        java.util.regex.Pattern.compile(" \\([a-z]+(?:, [a-z]+)*(?:; ([^()]*))?\\)$");

    /** Appends an option of the usage, given as its lines there, leaving out which commands take it. */
    private static void appendOption(StringBuilder sb, List<String> lines) {
        String text = String.join(" ", lines.stream().map(String::strip).toList());
        String synopsis = lines.get(0).substring(2, OPTION_COLUMN).strip();
        text = TAKEN_BY.matcher(text.substring(synopsis.length()).strip())
            .replaceFirst(m -> m.group(1) == null ? "" : java.util.regex.Matcher.quoteReplacement(" (" + m.group(1) + ")"));
        StringBuilder line = new StringBuilder(String.format(Locale.ROOT, "  %-" + (OPTION_COLUMN - 2) + "s", synopsis));
        boolean first = true;
        for (String word : text.split(" ")) {
            if (!first && line.length() + 1 + word.length() > USAGE_WIDTH) {
                sb.append(line).append('\n');
                line = new StringBuilder(" ".repeat(OPTION_COLUMN));
                first = true;
            }
            line.append(first ? "" : " ").append(word);
            first = false;
        }
        sb.append(line).append('\n');
    }

    private static String unknownCommand(String cmd) {
        return unknownCommand(cmd, "alang ");
    }

    /** {@code prefix} is what the suggestion starts with: "alang help " for a command named to `alang help`. */
    private static String unknownCommand(String cmd, String prefix) {
        // `alang prog.al`, as other languages run a file.
        if (cmd.endsWith(".al") && prefix.equals("alang ")) return "`" + cmd + "` is not a command; did you mean `alang run " + cmd + "`?";
        Set<String> commands = new TreeSet<>(OPTIONS.keySet());
        commands.remove("--version");
        commands.add("help");
        String guess = closest(cmd, commands);
        return "unknown command `" + cmd + "`" + (guess == null ? "" : " (did you mean `" + prefix + guess + "`?)")
            + "; run `alang help` for the commands";
    }

    /** An option no command takes: the closest one the command takes, else the closest any command takes. */
    private static String unknownOption(String opt, String cmd) {
        String guess = closest(opt, OPTIONS.get(cmd));
        if (guess == null) guess = closest(opt, KNOWN_OPTIONS);
        return "unknown option " + opt + (guess == null ? "" : " (did you mean " + guess + "?)")
            + "; see `alang help " + helpName(cmd) + "`";
    }

    /** The candidate nearest to what was typed, if it is near enough to be what was meant. */
    static String closest(String typed, Collection<String> candidates) {
        return Spelling.closest(typed, candidates, typed.replaceFirst("^-+", "").length());
    }

    /** The most positional arguments a command takes: the file, and for `call` the tool and its arguments. */
    private static int maxPositional(String cmd) {
        return switch (cmd) {
            case "call" -> 3;
            case "debug", "profile" -> 2;
            case "grammar", "version", "--version", "lsp" -> 0;
            default -> 1;
        };
    }

    /**
     * Whether the arguments ask for --json. They are scanned before they are parsed, so that a usage error
     * found before --json is reached is reported as JSON too. An option's value is skipped: in
     * `--filter --json`, --json is the filter.
     */
    private static boolean jsonRequested(String[] args) {
        for (int i = 1; i < args.length; i++) {
            if (args[i].equals("--json")) return true;
            if (VALUE_OPTIONS.contains(args[i])) i++;
        }
        return false;
    }

    /**
     * Reports a usage error and returns exit code 2. Where the output is JSON it stays JSON, on stdout:
     * `call`'s error object with code "usage_error", or {"ok": false, "error": message} for the others.
     */
    private int usageError(String cmd, boolean asJson, String message) {
        if (!asJson) {
            line(err, "alang: " + message);
        } else if (cmd.equals("call")) {
            line(out, Json.write(Json.obj("ok", false, "error", Json.obj("code", "usage_error", "message", message))));
        } else {
            line(out, Json.write(Json.obj("ok", false, "error", message)));
        }
        return 2;
    }

    static final class UsageException extends RuntimeException {
        UsageException(String m) {
            super(m);
        }
    }

    /**
     * True if Java changed the argument while decoding it with the host locale's charset: it replaces the
     * bytes it cannot decode (in the POSIX locale, every non-ASCII byte) with U+FFFD, so the text is not
     * what was typed. Checking for U+FFFD needs no system property, so the result stays the same everywhere.
     */
    static boolean undecodable(String arg) {
        return arg.indexOf('\uFFFD') >= 0;
    }

    static void requireDecodable(String arg) {
        if (undecodable(arg)) {
            throw new UsageException("the argument `" + arg + "` could not be decoded in this host locale; "
                + "use a UTF-8 locale such as C.UTF-8 (bin/alang does)");
        }
    }

    /** A limit: a negative one used to mean "no limit" without saying so. */
    private static long nonNegative(String value, String opt) {
        long n = wholeNumber(value, opt);
        if (n < 0) throw new UsageException(opt + " must be 0 (no limit) or more, found " + value);
        return n;
    }

    private static double percentage(String value, String opt) {
        double p;
        try {
            p = Double.parseDouble(value);
        } catch (NumberFormatException e) {
            throw new UsageException(opt + " expects a percentage from 0 to 100, found `" + value + "`");
        }
        if (!(p >= 0 && p <= 100)) throw new UsageException(opt + " must be a percentage from 0 to 100, found " + value);
        return p;
    }

    private static int positiveInt(String value, String opt) {
        long n = wholeNumber(value, opt);
        if (n < 1 || n > 100_000) throw new UsageException(opt + " must be from 1 to 100000, found " + value);
        return (int) n;
    }

    /** Seconds, such as 60 or 0.5, as whole milliseconds (rounded up, so that a limit is never 0 by accident). */
    private static long millis(String value, String opt) {
        BigDecimal seconds;
        try {
            seconds = new BigDecimal(value);
        } catch (NumberFormatException e) {
            throw new UsageException(opt + " expects a number of seconds, such as 60 or 0.5, found `" + value + "`");
        }
        if (seconds.signum() < 0) throw new UsageException(opt + " must be 0 (no limit) or more seconds, found " + value);
        try {
            return seconds.movePointRight(3).setScale(0, RoundingMode.CEILING).longValueExact();
        } catch (ArithmeticException e) {
            throw new UsageException(opt + " is too large: " + value + " seconds");
        }
    }

    /** A whole number; the message of Java's NumberFormatException ("For input string: ...") named no option. */
    private static long wholeNumber(String value, String opt) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new UsageException(opt + " expects a whole number, found `" + value + "`");
        }
    }

    private static String next(String[] args, int i, String opt) {
        if (i >= args.length) throw new UsageException(opt + " needs a value");
        return args[i];
    }

    /** For a directory given as the file: one of the .al files in it, as an example, if it has any. */
    private static String alFileIn(Path dir) {
        try (var files = Files.list(dir)) {
            return files.filter(f -> f.getFileName().toString().endsWith(".al") && Files.isRegularFile(f))
                .map(f -> f.normalize().toString()).sorted().findFirst().map(f -> ", such as " + f).orElse("");
        } catch (IOException | UncheckedIOException e) {
            return "";
        }
    }

    /** For a file that is not there: the one that was probably meant, the name with .al, or a near .al name. */
    private static String nearbyFile(Path p) {
        String name = p.getFileName() == null ? "" : p.getFileName().toString();
        if (!name.endsWith(".al") && Files.isRegularFile(p.resolveSibling(name + ".al"))) {
            return " (did you mean " + p.resolveSibling(name + ".al") + "?)";
        }
        Path dir = p.getParent() == null ? Path.of("") : p.getParent();
        try (var files = Files.list(dir.toString().isEmpty() ? Path.of(".") : dir)) {
            List<String> names = files.map(f -> f.getFileName().toString()).filter(f -> f.endsWith(".al")).toList();
            String guess = closest(name, names);
            return guess == null ? "" : " (did you mean " + dir.resolve(guess) + "?)";
        } catch (IOException | UncheckedIOException e) {
            return "";
        }
    }

    private Source file() {
        if (positional.isEmpty()) {
            throw new UsageException("missing source file; usage: " + commandHelp(command).lines().findFirst().orElseThrow().substring(7));
        }
        Path p = Path.of(positional.get(0));
        if (Files.isDirectory(p)) throw new UsageException(p + " is a directory; name a .al file" + alFileIn(p));
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(p);
        } catch (NoSuchFileException e) {
            throw new UsageException("file not found: " + p + nearbyFile(p));
        } catch (IOException e) {
            throw new UsageException("cannot read " + p + ": " + e.getMessage());
        }
        // Files.readString reported a byte that is not UTF-8 only as "Input length = 1".
        String text = Utf8.decode(bytes);
        if (text == null) {
            int at = Utf8.firstBad(bytes, bytes.length);
            throw new UsageException(p + " is not UTF-8 text (byte 0x" + String.format(Locale.ROOT, "%02x", bytes[at] & 0xFF)
                + " at offset " + at + "); save it as UTF-8");
        }
        return new Source(p.toString(), text);
    }

    // =================================================================== check

    Frontend.Result compile(Source src) {
        return Frontend.compile(src, maxStack);
    }

    /** Prints diagnostics in the requested format. Returns true if compilation succeeded. */
    boolean report(Frontend.Result r, Map<String, Object> jsonOut) {
        if (json) jsonOut.put("diagnostics", r.diags().toJson());
        else err.print(r.diags().renderText());
        return r.ok();
    }

    private int check(Source src) {
        Frontend.Result r = compile(src);
        Map<String, Object> j = Json.obj("ok", r.ok(), "file", src.path, "errors", r.diags().errorCount(), "warnings",
            r.diags().warningCount());
        report(r, j);
        MemoryReport mem = r.ok() ? r.check().memory() : null;
        StepBound steps = r.ok() ? r.check().steps() : null;
        if (json) {
            j.put("memory", mem == null ? null : mem.toJson());
            j.put("steps", steps == null ? null : steps.toJson());
            line(out, Json.write(j));
            return r.ok() ? 0 : 1;
        }
        if (!r.ok()) {
            int fixable = r.diags().fixableCount();
            line(err, "check failed: " + r.diags().errorCount() + " error(s), " + r.diags().warningCount() + " warning(s)"
                + (fixable == 0 ? "" : "; `alang fix " + src.path + " --write` fixes the " + fixable + " marked `= fix:`"));
            return 1;
        }
        Program p = r.program();
        int imported = p.files.size() - 1;
        String with = imported == 0 ? "" : " with " + imported + " imported file(s)";
        line(out, "ok: " + src.path + with + ": " + p.itemsOf(FnDecl.class).stream().filter(f -> f.closure == null).count() + " function(s), "
            + p.itemsOf(TestDecl.class).size() + " test(s), " + r.diags().warningCount() + " warning(s)");
        if (mem != null) {
            line(out, "memory: heap 0 B, static " + mem.staticBytes + " B, worst-case stack " + mem.maxStack() + " B");
            if (memoryTable) {
                out.print(String.format(Locale.ROOT, "  %-40s %12s %12s\n", "routine", "frame (B)", "stack (B)"));
                for (MemoryReport.Entry e : mem.routines) {
                    out.print(String.format(Locale.ROOT, "  %-40s %12d %12d%s\n", e.label(), e.frameBytes(),
                        e.stackBytes(), mem.roots.contains(e) ? "  (entry)" : ""));
                }
            }
        }
        if (steps != null) printSteps(steps);
        return 0;
    }

    /**
     * The step bound of `check`: the most steps a call of each tool and of main can take, the most of any test, and why
     * an entry point that has no bound has none; with --steps, the bound of every function and test.
     */
    private void printSteps(StepBound steps) {
        List<String> calls = new ArrayList<>();
        long tests = 0;
        int bounded = 0;
        int open = 0;
        List<StepBound.Entry> unbounded = new ArrayList<>();
        for (StepBound.Entry e : steps.roots) {
            boolean test = !(e.routine() instanceof FnDecl);
            if (!e.bounded() && test) {
                open++;
            } else if (!e.bounded()) {
                unbounded.add(e);
            } else if (test) {
                tests = Math.max(tests, e.maxSteps());
                bounded++;
            } else {
                calls.add(((FnDecl) e.routine()).name + " " + e.maxSteps());
            }
        }
        List<String> parts = new ArrayList<>();
        if (!calls.isEmpty()) parts.add("at most, per call: " + String.join(", ", calls));
        if (open == 0 && bounded > 0) parts.add((bounded == 1 ? "the test at most " : "each test at most ") + tests);
        if (open > 0) parts.add(open + " test(s) without a bound" + (bounded > 0 ? ", the rest at most " + tests : ""));
        if (!parts.isEmpty()) line(out, "steps: " + String.join("; ", parts));
        // A test that has none has it through a function it calls, whose reason --steps shows.
        for (StepBound.Entry e : unbounded) line(out, "steps: fn " + ((FnDecl) e.routine()).name + " has no bound: " + steps.explain(e.why()));
        if (!stepsTable) return;
        out.print(String.format(Locale.ROOT, "  %-40s %18s\n", "routine", "max steps"));
        for (StepBound.Entry e : steps.routines) {
            out.print(String.format(Locale.ROOT, "  %-40s %18s%s\n", e.label(), e.bounded() ? Long.toString(e.maxSteps()) : "no bound",
                steps.roots.contains(e) ? "  (entry)" : ""));
            if (!e.bounded()) out.print("    " + steps.explain(e.why()) + "\n");
        }
    }

    // =================================================================== run

    private int runMain(Source src) {
        Frontend.Result r = compile(src);
        Map<String, Object> j = Json.obj("ok", false, "file", src.path);
        if (!report(r, j)) return failCompile(r, j);
        FnDecl main = r.program().function("main");
        if (main == null) {
            String msg = "no `fn main()` in " + src.path + "; use `alang test` for tests or `alang call` for tools";
            return fail(j, msg);
        }
        byte[] input = mainInput(main, in);
        CappedOutput captured = json ? new CappedOutput(MAX_CAPTURED_OUTPUT) : null;
        OutputStream sink = json ? captured : out;
        Interpreter interp = new Interpreter(src, sink, maxSteps);
        interp.host(approving(Hosts.load(hostsFile, replayFile).get(), true));
        Trap trap = null;
        try {
            interp.runMain(main, input);
        } catch (Trap t) {
            trap = t;
        }
        out.flush();
        if (json) {
            j.put("ok", trap == null);
            putStdout(j, captured);
            j.put("trap", trap == null ? null : trapJson(src, trap));
            if (!interp.hostCalls().isEmpty()) j.put("host_calls", interp.hostCalls());
            j.put("steps", interp.steps());
            line(out, Json.write(j));
        } else if (trap != null) {
            err.writeBytes(renderTrapBytes(src, trap));
        }
        return trap == null ? 0 : 1;
    }

    int failCompile(Frontend.Result r, Map<String, Object> j) {
        if (json) {
            j.put("ok", false);
            line(out, Json.write(j));
        } else {
            line(err, "check failed: " + r.diags().errorCount() + " error(s)");
        }
        return 1;
    }

    /**
     * A trap as JSON. Its line and column are in the file given on the command line, which `run` and
     * `test` name once at the top level and `call` leaves out, as the caller passed it; a trap in an
     * imported file has a "file" key, that file's path.
     */
    static Map<String, Object> trapJson(Source src, Trap t) {
        Source file = t.span.file() == null ? src : t.span.file();
        Map<String, Object> j = Json.obj("code", t.code.name(), "title", t.code.title, "message", t.getMessage());
        if (file != src) j.put("file", file.path);
        j.put("line", t.span.line());
        j.put("column", t.span.col());
        j.put("source_line", file.line(t.span.line()));
        j.put("trace", t.trace);
        j.put("hint", t.hint());
        return j;
    }

    /** The trap as text; a byte of a str value in the message that is not UTF-8 becomes U+FFFD. */
    public static String renderTrap(Source src, Trap t) {
        return new String(renderTrapBytes(src, t), StandardCharsets.UTF_8);
    }

    /**
     * The trap as it goes to stderr, byte for byte: the message keeps the bytes of the str values in it,
     * as the C backend writes them, even where they are not UTF-8.
     */
    public static byte[] renderTrapBytes(Source src, Trap t) {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        bytes.writeBytes(("trap[" + t.code.name() + "]: ").getBytes(StandardCharsets.UTF_8));
        bytes.writeBytes(t.messageBytes());
        StringBuilder sb = new StringBuilder();
        sb.append('\n');
        Diagnostics.excerpt(sb, src, t.span);
        for (String frame : t.trace) sb.append("  in ").append(frame).append('\n');
        sb.append("  = hint: ").append(t.hint()).append('\n');
        bytes.writeBytes(sb.toString().getBytes(StandardCharsets.UTF_8));
        return bytes.toByteArray();
    }

    /**
     * What a main that takes a str gets: the standard input, all of it, as bytes. One byte past its capacity is enough
     * to know the input does not fit, which traps; reading on would hold an input of any size in memory first.
     */
    static byte[] mainInput(FnDecl main, InputStream in) {
        if (main.paramVars.isEmpty()) return new byte[0];
        try {
            return in.readNBytes(Interpreter.inputCapacity(main.paramVars.get(0)) + 1);
        } catch (IOException e) {
            throw new UsageException("cannot read stdin: " + e.getMessage());
        }
    }

    /** Reports {@code msg} as the "error" of {@code j} with --json, or as text on stderr: exit status 1. */
    int fail(Map<String, Object> j, String msg) {
        if (json) {
            j.put("error", msg);
            line(out, Json.write(j));
        } else {
            line(err, "alang: " + msg);
        }
        return 1;
    }

    /** Whether the commands come from a person at a terminal: the process's own stdin, with a console. */
    boolean interactiveStdin() {
        return in == System.in && System.console() != null;
    }

    /** `alang lsp`: the language server, on the process's own stdin and stdout. */
    private int lsp() {
        try {
            return new LanguageServer(in, out).run();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * {@code host}, with the calls of host fns declared `confirm` approved as the options say: a replay as recorded; one
     * named by --approve (or every one, for --approve all) at once; another, when {@code ask} and there is a terminal,
     * by the person at it; otherwise declined (R0018).
     */
    Host approving(Host host, boolean ask) {
        if (replayFile != null) return host;
        Set<String> names = Set.copyOf(approve);
        java.io.Console console = ask && System.console() != null && System.console().isTerminal() ? System.console() : null;
        return host.approving((name, shown) -> {
            if (names.contains("all") || names.contains(name)) return true;
            if (console == null) return false;
            String answer = console.readLine("alang: allow %s(%s)? [y/N] ", name, Json.write(shown));
            return answer != null && (answer.strip().equalsIgnoreCase("y") || answer.strip().equalsIgnoreCase("yes"));
        });
    }

    /**
     * The captured output; when it was longer than {@link #MAX_CAPTURED_OUTPUT}, also "stdout_truncated":
     * true and "stdout_bytes", the length of the whole output.
     */
    static void putStdout(Map<String, Object> j, CappedOutput captured) {
        j.put("stdout", captured.text());
        if (captured.truncated()) {
            j.put("stdout_truncated", true);
            j.put("stdout_bytes", captured.total());
        }
    }

    static String truncationNote(CappedOutput captured) {
        return "output truncated: the program printed " + captured.total() + " bytes, only the first "
            + MAX_CAPTURED_OUTPUT + " are kept";
    }

    /** Writes a line ending in '\n' on every platform, unlike PrintStream's OS-dependent newline. */
    static void line(PrintStream p, String s) {
        p.print(s);
        p.print('\n');
    }

    /** A backticked span in a catalog text, kept as code. (Ast.Pattern is a match pattern, hence the full name.) */
    static final java.util.regex.Pattern CODE_SPAN = java.util.regex.Pattern.compile("`[^`\n]+`");

}
