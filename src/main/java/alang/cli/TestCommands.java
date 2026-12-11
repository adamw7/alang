package alang.cli;

import alang.ast.Ast.*;
import alang.ast.Builtin;
import alang.cgen.CGen;
import alang.check.*;
import alang.diag.*;
import alang.interp.*;
import alang.types.Type;
import alang.util.*;
import java.io.*;
import java.math.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermission;
import java.util.*;

/**
 * The commands that run a program to see what it does: `test`, `cover`, `profile`, `fuzz` and `debug`. Part of
 * {@link Main}, which parses their options and reports their usage errors.
 */
final class TestCommands {
    private final Main cli;

    TestCommands(Main cli) {
        this.cli = cli;
    }

    /** A tool's result, as the debugger's last event shows it: JSON, and the text print() would write. */
    record ToolResult(Object json, String text) {}

    int cover(Source src) {
        Frontend.Result r = cli.compile(src);
        Map<String, Object> j = Json.obj("ok", false, "file", src.path);
        if (!cli.report(r, j)) return cli.failCompile(r, j);
        CoverReport cover = new CoverReport();
        int passed = 0;
        List<String> failed = new ArrayList<>();
        for (TestDecl t : r.program().itemsOf(TestDecl.class)) {
            if (cli.filter != null && !t.name.contains(cli.filter)) continue;
            Interpreter interp = new Interpreter(src, OutputStream.nullOutputStream(), cli.maxSteps);
            interp.attach(cover);
            try {
                interp.runTest(t);
                passed++;
            } catch (Trap e) {
                failed.add(t.name);
            }
        }
        List<CoverReport.FileCover> files = cover.files(r.program(), src);
        int statements = 0;
        int run = 0;
        for (CoverReport.FileCover fc : files) {
            statements += fc.statements.size();
            run += fc.statementsRun;
        }
        double total = statements == 0 ? 100.0 : 100.0 * run / statements;
        boolean belowMin = cli.minPercent != null && total < cli.minPercent;
        boolean ok = failed.isEmpty() && !belowMin;
        if (cli.json) {
            List<Object> fs = new ArrayList<>();
            for (CoverReport.FileCover fc : files) {
                fs.add(Json.obj("file", fc.file.path, "statements", fc.statements.size(), "statements_run", fc.statementsRun,
                    "percent", Double.valueOf(CoverReport.percent(fc.percent())), "blocks", fc.blocks.size(), "blocks_run",
                    fc.blocksRun, "lines_not_run", new ArrayList<Object>(fc.missedLines.stream().map(l -> (Object) (long) l).toList())));
            }
            j.put("ok", ok);
            j.put("tests_passed", passed);
            j.put("tests_failed", failed);
            j.put("statements", statements);
            j.put("statements_run", run);
            j.put("percent", Double.valueOf(CoverReport.percent(total)));
            if (cli.minPercent != null) j.put("min", cli.minPercent);
            j.put("files", fs);
            Main.line(cli.out, Json.write(j));
        } else {
            for (CoverReport.FileCover fc : files) {
                Main.line(cli.out, fc.file.path + ": " + fc.statementsRun + " of " + fc.statements.size() + " statements ("
                    + CoverReport.percent(fc.percent()) + "%), " + fc.blocksRun + " of " + fc.blocks.size() + " blocks");
                if (!fc.missedLines.isEmpty()) Main.line(cli.out, "  not run: " + (fc.missedLines.size() == 1 ? "line " : "lines ") + CoverReport.ranges(fc.missedLines));
            }
            Main.line(cli.out, "");
            Main.line(cli.out, "total: " + run + " of " + statements + " statements (" + CoverReport.percent(total) + "%), from "
                + (passed + failed.size()) + " test(s)");
            for (String name : failed) Main.line(cli.err, "test \"" + name + "\" failed; `alang test` shows why");
            if (belowMin) Main.line(cli.err, "coverage " + CoverReport.percent(total) + "% is below --min " + cli.minPercent);
        }
        return ok ? 0 : 1;
    }

    int profile(Source src) {
        Frontend.Result r = cli.compile(src);
        Map<String, Object> j = Json.obj("ok", false, "file", src.path);
        if (!cli.report(r, j)) return cli.failCompile(r, j);
        Program p = r.program();
        // The program's output goes to stderr in text, so that stdout is the table; --json keeps it in the report.
        CappedOutput captured = new CappedOutput(Main.MAX_CAPTURED_OUTPUT);
        Interpreter interp = new Interpreter(src, cli.json ? captured : cli.err, cli.maxSteps);
        interp.host(cli.approving(Hosts.load(cli.hostsFile, cli.replayFile).get(), true));
        Profiler profiler = new Profiler(interp);
        interp.attach(profiler);
        String what;
        Runnable target;
        if (cli.debugTest != null && cli.debugTool != null) throw new Main.UsageException("give --test or --call, not both");
        if (cli.debugTest != null) {
            List<TestDecl> found = testsNamed(p, cli.debugTest);
            if (found.size() != 1) {
                return cli.fail(j, found.isEmpty() ? "no test name contains \"" + cli.debugTest + "\""
                    : "--test \"" + cli.debugTest + "\" matches " + found.size() + " tests; give one's whole name");
            }
            TestDecl t = found.get(0);
            what = "test \"" + t.name + "\"";
            target = () -> interp.runTest(t);
        } else if (cli.debugTool != null) {
            FnDecl f = p.function(cli.debugTool);
            if (f == null || !f.tool) return cli.fail(j, "no tool fn `" + cli.debugTool + "` in " + src.path);
            Object[] args;
            try {
                args = ToolCalls.toolArguments(f, Json.parse(cli.positional.size() > 1 ? cli.positional.get(1) : "{}"));
            } catch (Json.ParseException e) {
                return cli.fail(j, "arguments are not valid JSON: " + e.getMessage());
            } catch (JsonValues.DecodeException e) {
                return cli.fail(j, "bad arguments: " + e.getMessage());
            }
            what = "tool fn " + f.name;
            target = () -> interp.call(f, args, f.nameSpan);
        } else {
            FnDecl main = p.function("main");
            if (main == null) return cli.fail(j, "no `fn main()` in " + src.path + "; profile a test with --test, or a tool with --call");
            if (cli.positional.size() > 1) throw new Main.UsageException("JSON arguments go with --call");
            byte[] stdin = Main.mainInput(main, cli.in);
            what = "fn main";
            target = () -> interp.runMain(main, stdin);
        }
        Trap trap = null;
        try {
            target.run();
        } catch (Trap t) {
            trap = t;
        }
        profiler.finish();
        long steps = interp.steps();
        List<Profiler.Cost> costs = profiler.costs();
        if (cli.json) {
            List<Object> rows = new ArrayList<>();
            for (Profiler.Cost c : costs) rows.add(Json.obj("function", c.name, "calls", c.calls, "self", c.self, "total", c.total));
            j.put("ok", trap == null);
            j.put("run", what);
            j.put("steps", steps);
            j.put("functions", rows);
            Main.putStdout(j, captured);
            j.put("trap", trap == null ? null : Main.trapJson(src, trap));
            Main.line(cli.out, Json.write(j));
        } else {
            cli.err.flush();
            Main.line(cli.out, what + ": " + steps + " steps" + (trap == null ? "" : ", stopped by trap " + trap.code.name()));
            Main.line(cli.out, String.format(Locale.ROOT, "%12s %7s %12s %7s %8s  %s", "self", "%", "total", "%", "calls", "function"));
            for (Profiler.Cost c : costs) {
                Main.line(cli.out, String.format(Locale.ROOT, "%12d %6.1f%% %12d %6.1f%% %8d  %s", c.self, share(c.self, steps), c.total,
                    share(c.total, steps), c.calls, c.name));
            }
            if (trap != null) cli.err.writeBytes(Main.renderTrapBytes(src, trap));
        }
        return trap == null ? 0 : 1;
    }

    static double share(long part, long whole) {
        return whole == 0 ? 0 : 100.0 * part / whole;
    }

    int test(Source src) {
        Frontend.Result r = cli.compile(src);
        Map<String, Object> j = Json.obj("ok", false, "file", src.path);
        if (!cli.report(r, j)) return cli.failCompile(r, j);
        List<TestDecl> selected = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (TestDecl t : r.program().itemsOf(TestDecl.class)) {
            names.add("\"" + t.name + "\"");
            if (cli.filter == null || t.name.contains(cli.filter)) selected.add(t);
        }
        if (cli.filter != null && selected.isEmpty()) {
            // A filter with a typo used to run no test and pass.
            String msg = "no test name contains \"" + cli.filter + "\"; "
                + (names.isEmpty() ? src.path + " has no tests" : "the tests are " + String.join(", ", names));
            if (cli.json) {
                j.put("error", msg);
                j.put("passed", 0);
                j.put("failed", 0);
                j.put("tests", List.of());
                Main.line(cli.out, Json.write(j));
            } else {
                Main.line(cli.err, "alang: " + msg);
            }
            return 1;
        }
        List<Object> results = new ArrayList<>();
        int passed = 0;
        int failed = 0;
        for (TestDecl t : selected) {
            CappedOutput captured = new CappedOutput(Main.MAX_CAPTURED_OUTPUT);
            Interpreter interp = new Interpreter(src, captured, cli.maxSteps);
            Trap trap = null;
            try {
                interp.runTest(t);
            } catch (Trap e) {
                trap = e;
            }
            String stdout = captured.text();
            if (trap == null) passed++;
            else failed++;
            if (cli.json) {
                Map<String, Object> one = Json.obj("name", t.name, "ok", trap == null, "line", t.span.line());
                if (t.expectedTrap != null) one.put("traps", t.expectedTrap.name());
                Main.putStdout(one, captured);
                one.put("trap", trap == null ? null : Main.trapJson(src, trap));
                results.add(one);
            } else {
                Main.line(cli.out, "test \"" + t.name + "\" ... " + (trap == null ? "ok" : "FAILED"));
                if (trap != null) {
                    cli.out.flush();
                    if (!stdout.isEmpty()) {
                        Main.line(cli.err, "  output:");
                        // Every line, blank ones included; only the newline that ends the output starts no line.
                        String body = stdout.endsWith("\n") ? stdout.substring(0, stdout.length() - 1) : stdout;
                        for (String line : body.split("\n", -1)) Main.line(cli.err, line.isEmpty() ? "" : "    " + line);
                        if (captured.truncated()) Main.line(cli.err, "    " + Main.truncationNote(captured));
                    }
                    cli.err.writeBytes(indented(Main.renderTrapBytes(src, trap)));
                }
            }
        }
        if (cli.json) {
            j.put("ok", failed == 0);
            j.put("passed", passed);
            j.put("failed", failed);
            j.put("tests", results);
            Main.line(cli.out, Json.write(j));
        } else {
            Main.line(cli.out, "");
            Main.line(cli.out, (passed + failed) + " test(s): " + passed + " passed, " + failed + " failed");
        }
        return failed == 0 ? 0 : 1;
    }

    /**
     * Each line of {@code text} indented by two spaces, byte for byte, so the bytes of str values in a trap
     * message survive even where they are not UTF-8. Only '\n' ends a line: String.indent also broke lines
     * at a '\r', so panic("a\rb") showed a line break that `alang run` does not.
     */
    static byte[] indented(byte[] text) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(text.length + 64);
        boolean lineStart = true;
        for (byte b : text) {
            if (lineStart) {
                out.write(' ');
                out.write(' ');
            }
            out.write(b);
            lineStart = b == '\n';
        }
        return out.toByteArray();
    }

    /**
     * `alang debug`: fn main, the test --test names, or the tool --call names, run under {@link Debug}, which reads
     * its commands from stdin. Compile errors and a bad target are reported as `run` reports them.
     */
    int debug(Source src) {
        if (cli.debugTest != null && cli.debugTool != null) throw new Main.UsageException("--test and --call cannot be used together");
        if (cli.positional.size() > 1 && cli.debugTool == null) {
            throw new Main.UsageException("unexpected argument `" + cli.positional.get(1) + "`: JSON arguments go with --call TOOL");
        }
        Frontend.Result r = cli.compile(src);
        Map<String, Object> j = Json.obj("ok", false, "file", src.path);
        if (!cli.report(r, j)) return cli.failCompile(r, j);
        Program p = r.program();
        Debug.Target target;
        if (cli.debugTest != null) {
            List<TestDecl> found = testsNamed(p, cli.debugTest);
            if (found.size() != 1) {
                List<String> names = new ArrayList<>();
                for (TestDecl t : p.itemsOf(TestDecl.class)) names.add("\"" + t.name + "\"");
                List<String> hits = new ArrayList<>();
                for (TestDecl t : found) hits.add("\"" + t.name + "\"");
                return cli.fail(j, found.isEmpty()
                    ? "no test name contains \"" + cli.debugTest + "\"; " + (names.isEmpty() ? src.path + " has no tests"
                        : "the tests are " + String.join(", ", names))
                    : "--test \"" + cli.debugTest + "\" matches " + found.size() + " tests: " + String.join(", ", hits)
                        + "; give one's whole name");
            }
            TestDecl t = found.get(0);
            target = in -> {
                in.runTest(t);
                return null;
            };
        } else if (cli.debugTool != null) {
            FnDecl f = p.function(cli.debugTool);
            if (f == null || !f.tool) {
                List<String> tools = new ArrayList<>();
                for (FnDecl fd : p.itemsOf(FnDecl.class)) if (fd.tool) tools.add(fd.name);
                return cli.fail(j, (f == null ? "no function `" + cli.debugTool + "`" : "`" + cli.debugTool + "` is not declared as `tool fn`")
                    + "; available tools: " + tools);
            }
            Object[] args;
            try {
                String text = cli.positional.size() > 1 ? cli.positional.get(1) : "{}";
                if (Main.undecodable(text)) {
                    return cli.fail(j, "the JSON argument could not be decoded in this host locale; use a UTF-8 locale such as C.UTF-8");
                }
                args = ToolCalls.toolArguments(f, Json.parse(text));
            } catch (Json.ParseException e) {
                return cli.fail(j, "arguments are not valid JSON: " + e.getMessage());
            } catch (JsonValues.DecodeException e) {
                return cli.fail(j, "bad arguments: " + e.getMessage());
            }
            target = in -> {
                Object v = in.call(f, args, f.nameSpan);
                if (f.ret instanceof Type.Void) return null;
                Object jv;
                try {
                    jv = JsonValues.toJson(v, f.ret);
                } catch (JsonValues.EncodeException e) {
                    jv = null;
                }
                return new ToolResult(jv, alang.interp.Format.toText(v, f.ret));
            };
        } else {
            FnDecl main = p.function("main");
            if (main == null) return cli.fail(j, "no `fn main()` in " + src.path + "; debug a test with --test or a tool with --call");
            byte[] input = new byte[0];
            if (!main.paramVars.isEmpty() && cli.inputFile != null) {
                try (InputStream f = Files.newInputStream(Path.of(cli.inputFile))) {
                    input = f.readNBytes(Interpreter.inputCapacity(main.paramVars.get(0)) + 1);
                } catch (NoSuchFileException e) {
                    throw new Main.UsageException("file not found: " + cli.inputFile);
                } catch (IOException e) {
                    throw new Main.UsageException("cannot read " + cli.inputFile + ": " + e.getMessage());
                }
            } else if (cli.inputFile != null) {
                throw new Main.UsageException("--input given, but fn main in " + src.path + " takes no input");
            }
            byte[] given = input;
            target = in -> {
                in.runMain(main, given);
                return null;
            };
        }
        java.io.ByteArrayOutputStream held = cli.json ? new java.io.ByteArrayOutputStream() : null;
        Interpreter interp = new Interpreter(src, cli.json ? held : cli.out, cli.maxSteps);
        interp.host(cli.approving(Hosts.load(cli.hostsFile, cli.replayFile).get(), true));
        java.io.BufferedReader commands = new java.io.BufferedReader(new java.io.InputStreamReader(cli.in, StandardCharsets.UTF_8));
        boolean interactive = cli.interactiveStdin();
        Debug d = new Debug(src, p, commands, cli.out, cli.json, interactive, cli.maxStops, held, r.check().expressions());
        int code = d.session(interp, target, cli.breaks);
        cli.out.flush();
        return code;
    }

    /** The test named exactly {@code name}, else every test whose name contains it. */
    static List<TestDecl> testsNamed(Program p, String name) {
        List<TestDecl> found = new ArrayList<>();
        for (TestDecl t : p.itemsOf(TestDecl.class)) {
            if (t.name.equals(name)) return List.of(t);
            if (t.name.contains(name)) found.add(t);
        }
        return found;
    }

    /**
     * Calls the tools, and a main that takes input, at their limits ({@link Fuzz}). Exit code 1 when a call
     * traps or a tool returns a result JSON cannot hold: each distinct trap, and each place in a result, is
     * reported once, with the first arguments that hit it.
     */
    int fuzz(Source src) {
        Frontend.Result r = cli.compile(src);
        Map<String, Object> j = Json.obj("ok", false, "file", src.path);
        if (!cli.report(r, j)) return cli.failCompile(r, j);
        List<Fuzz.Entry> entries = Fuzz.run(r.program(), src, cli.maxSteps);
        int calls = 0;
        int traps = 0;
        int badResults = 0;
        List<Object> list = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        for (Fuzz.Entry e : entries) {
            calls += e.calls();
            traps += e.findings().size();
            badResults += e.badResults().size();
            List<Object> found = new ArrayList<>();
            text.append(e.tool() ? "tool " : "fn ").append(e.name()).append(": ").append(e.calls()).append(" call(s), ")
                .append(problems(e.findings().size(), e.badResults().size())).append('\n');
            for (Fuzz.Finding f : e.findings()) {
                Map<String, Object> t = Main.trapJson(src, f.trap());
                t.put(e.tool() ? "arguments" : "input", f.input());
                if (!f.hostCalls().isEmpty()) t.put("host_calls", f.hostCalls());
                found.add(t);
                String trap = Main.renderTrap(src, f.trap());
                text.append(trap.endsWith("\n") ? trap : trap + "\n");
                text.append("  = ").append(e.tool() ? "arguments: " : "input: ").append(abbreviated(f.input())).append("\n");
                // The replies the fuzzer gave, the last ones first to go: the trap followed the last.
                List<Object> asked = f.hostCalls();
                int from = Math.max(0, asked.size() - 4);
                if (from > 0) text.append("  = host fns replied ").append(from).append(" time(s) before these:\n");
                for (Object call : asked.subList(from, asked.size())) {
                    Map<?, ?> c = (Map<?, ?>) call;
                    text.append("  = host fn ").append(c.get("fn")).append(" replied: ")
                        .append(abbreviated(c.containsKey("result") ? c.get("result") : "(no reply)")).append("\n");
                }
                text.append("\n");
            }
            List<Object> bad = new ArrayList<>();
            for (Fuzz.BadResult b : e.badResults()) {
                Map<String, Object> o = Json.obj("code", "bad_result", "message", b.message(), "arguments", b.input());
                if (!b.hostCalls().isEmpty()) o.put("host_calls", b.hostCalls());
                bad.add(o);
                text.append("bad_result: ").append(b.message()).append('\n');
                text.append("  = arguments: ").append(abbreviated(b.input())).append("\n\n");
            }
            Map<String, Object> entry = Json.obj("name", e.name(), "kind", e.tool() ? "tool" : "main", "calls", e.calls(),
                "traps", found);
            if (e.tool()) entry.put("bad_results", bad);
            list.add(entry);
        }
        boolean clean = traps == 0 && badResults == 0;
        if (cli.json) {
            j.put("ok", clean);
            j.put("calls", calls);
            j.put("entries", list);
            Main.line(cli.out, Json.write(j));
        } else if (entries.isEmpty()) {
            Main.line(cli.out, "fuzz: " + src.path + " has no `tool fn` and no fn main(input: str[N]) to call");
        } else {
            cli.out.print(text);
            Main.line(cli.out, "fuzz: " + problems(traps, badResults) + " in " + calls + " call(s)");
        }
        return clean ? 0 : 1;
    }

    /** "no traps", "2 trap(s)", "1 bad result(s)" or both: what fuzz found. */
    static String problems(int traps, int badResults) {
        if (badResults == 0) return traps == 0 ? "no traps" : traps + " trap(s)";
        return (traps == 0 ? "" : traps + " trap(s), ") + badResults + " bad result(s)";
    }

    /** JSON with each string of more than 60 characters cut short: "a b c d … (1024 bytes)". */
    static String abbreviated(Object v) {
        return Json.write(shorten(v));
    }

    static Object shorten(Object v) {
        if (v instanceof String s && s.length() > 60) {
            return s.substring(0, 48) + "… (" + s.getBytes(StandardCharsets.UTF_8).length + " bytes)";
        }
        if (v instanceof List<?> l && l.size() > 8) {
            List<Object> out = new ArrayList<>();
            for (int i = 0; i < 6; i++) out.add(shorten(l.get(i)));
            out.add("… (" + l.size() + " elements)");
            return out;
        }
        if (v instanceof List<?> l) return l.stream().map(TestCommands::shorten).toList();
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) out.put(String.valueOf(e.getKey()), shorten(e.getValue()));
            return out;
        }
        return v;
    }
}
