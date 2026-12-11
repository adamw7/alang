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
 * The commands that hand a program's tools to a caller: `tools` (their definitions), `call` (one call) and `serve`
 * (all of them over MCP, with the files and network options that a server needs checked first). How a call runs and
 * is reported is {@link ToolCalls}, shared with the MCP server and the embedding API. Part of {@link Main}, which
 * parses their options and reports their usage errors.
 */
final class ToolCommands {
    private final Main cli;

    ToolCommands(Main cli) {
        this.cli = cli;
    }

    /** How often `serve --watch` looks at the program's files. A change is served once two looks agree. */
    static final long WATCH_MILLIS = 300;

    /**
     * Who other than its owner may read or change a file by its permission bits, as "read by its group and changed by
     * other users"; whether anyone may read it; and the type of its file system when that has fixed permissions, which
     * chmod cannot change (FAT, SMB), or null.
     */
    record Exposure(String who, boolean readable, String fileSystem) {}

    /** File systems whose permissions come from how they are mounted, not from each file's mode. */
    static final Set<String> FIXED_PERMISSIONS = Set.of("vfat", "msdos", "exfat", "fuseblk", "cifs", "smb3", "smbfs");

    int tools(Source src) {
        Frontend.Result r = cli.compile(src);
        Map<String, Object> j = Json.obj("ok", false, "file", src.path);
        if (!cli.report(r, j)) return cli.failCompile(r, j);
        List<Object> list = new ArrayList<>();
        for (FnDecl f : r.program().itemsOf(FnDecl.class)) {
            if (!f.tool) continue;
            list.add(toolSchema(f, r.program(), src));
        }
        Main.line(cli.out, Json.write(list));
        return 0;
    }

    /**
     * A tool definition in the shape of the Messages API's `tools`, with `input_examples` when the tests
     * call the tool with constant arguments.
     */
    Map<String, Object> toolSchema(FnDecl f, Program p, Source src) {
        Map<String, Object> tool = Json.obj("name", f.name, "description", ToolDefinitions.description(f),
            "input_schema", ToolDefinitions.inputSchema(f));
        List<Object> examples = ToolExamples.of(f, p, src, cli.maxSteps);
        if (!examples.isEmpty()) tool.put("input_examples", examples);
        return tool;
    }

    int call(Source src) {
        if (cli.positional.size() < 2) throw new Main.UsageException("usage: alang call <file.al> <tool> [json-arguments]");
        String name = cli.positional.get(1);
        // Arguments come from argv, or from stdin only when asked for with `-`: reading stdin by default
        // made a call without arguments wait forever whenever the caller left stdin open.
        String given = cli.positional.size() >= 3 ? cli.positional.get(2) : null;
        boolean fromArgv = given != null && !given.equals("-");
        String argText;
        if (given == null) {
            argText = "{}";
        } else if (fromArgv) {
            argText = given;
        } else {
            argText = readStdinUtf8();
            if (argText != null && argText.isBlank()) argText = "{}";
        }
        Frontend.Result r = cli.compile(src);
        Map<String, Object> j = new LinkedHashMap<>();
        if (!r.ok()) {
            Main.line(cli.out, Json.write(Json.obj("ok", false, "error", Json.obj("code", "compile_error", "message",
                "the program has compile errors"), "diagnostics", r.diags().toJson())));
            return 1;
        }
        FnDecl f = r.program().function(name);
        if (f == null || !f.tool) {
            List<String> tools = new ArrayList<>();
            for (FnDecl fd : r.program().itemsOf(FnDecl.class)) if (fd.tool) tools.add(fd.name);
            String msg = f == null ? "no function `" + name + "`" : "`" + name + "` is not declared as `tool fn`";
            return callError(j, "bad_tool", msg + "; available tools: " + tools);
        }
        if (fromArgv && Main.undecodable(argText)) {
            // Refuse rather than silently computing a locale-dependent result.
            return callError(j, "bad_arguments", "the JSON argument contains characters that could not be decoded in this "
                + "host locale; pass the arguments on stdin with `-`, or use a UTF-8 locale such as C.UTF-8");
        }
        if (argText == null) {
            // A lenient decoder would have replaced the bad bytes with U+FFFD and called the tool anyway.
            return callError(j, "bad_arguments", "the JSON arguments on stdin are not valid UTF-8");
        }
        Object parsed;
        try {
            parsed = Json.parse(argText);
        } catch (Json.ParseException e) {
            return callError(j, "bad_json", "arguments are not valid JSON: " + e.getMessage());
        }
        Host host = cli.approving(Hosts.load(cli.hostsFile, cli.replayFile).get(), true);
        Meter meter = new Meter(cli.maxSteps);
        Map<String, Object> report;
        try (Watchdog watchdog = new Watchdog(cli.timeoutMillis)) {
            Watchdog.Alarm alarm = watchdog.watch(meter);
            report = ToolCalls.callTool(src, f, parsed, meter, host);
            alarm.off();
        }
        Main.line(cli.out, Json.write(report));
        return report.get("ok") == Boolean.TRUE ? 0 : 1;
    }

    /**
     * Serves the tools over MCP until stdin ends. Stdout carries only protocol messages, so diagnostics,
     * warnings included, go to stderr, and a program with errors does not start a server at all. With
     * --watch, a later version with errors is reported there too, and the one before it stays served.
     *
     * <p>Stderr is then the operator's log, a {@link ServeLog}, which all of it goes through once the options are
     * read: over stdio, lines of text, one per tool call among them; over --http, one JSON object a line and
     * nothing else, the program's diagnostics included.
     */
    int serve(Source src) {
        if (cli.http == null && (cli.tokenFile != null || !cli.allowOrigins.isEmpty() || cli.tlsCert != null || cli.tlsKey != null || cli.tlsPqOnly)) {
            throw new Main.UsageException("--token-file, --allow-origin, --tls-cert, --tls-key and --tls-pq-only go with --http");
        }
        if ((cli.tlsCert == null) != (cli.tlsKey == null)) {
            throw new Main.UsageException("--tls-cert and --tls-key go together: HTTPS needs the certificate and its key");
        }
        if (cli.tlsPqOnly && cli.tlsCert == null) {
            throw new Main.UsageException("--tls-pq-only goes with --tls-cert and --tls-key: plain HTTP has no key exchange");
        }
        HttpTransport.Config config = cli.http == null ? null : httpConfig();
        ServeLog log = config == null ? ServeLog.text(cli.err) : HttpTransport.jsonLog(cli.err);
        boolean builtin = !cli.noAlangSkill;
        String missing = builtin ? Skills.builtinError() : null;
        if (missing != null) {
            // The tools do not need the guide: serve them without it rather than not at all.
            builtin = false;
            String why = "the built-in skill skill://alang/SKILL.md is not served: " + missing + " (--no-alang-skill leaves it out)";
            log.log(Json.obj("event", "warning", "skill", Skills.BUILTIN, "detail", why), "alang: " + why + "\n");
        }
        Skills skills = cli.skillDirs.isEmpty() && !builtin ? null : loadSkills(builtin);
        for (String[] secret : new String[][] {{"--token-file", cli.tokenFile}, {"--tls-key", cli.tlsKey}}) {
            Exposure shared = secret[1] == null ? null : exposure(Path.of(secret[1]));
            if (shared != null) {
                boolean key = secret[0].equals("--tls-key");
                String why = secret[0] + " " + secret[1] + " can be " + shared.who() + ": "
                    + (shared.readable()
                        ? "anyone who reads it can " + (key ? "pass for this server" : "call the tools")
                        : "anyone who changes it can " + (key ? "replace the server's key" : "set a token of their own and call the tools"))
                    + "; " + (shared.fileSystem() == null
                        ? "make it the server's own with: chmod 600 " + shellQuote(secret[1])
                        : "its file system (" + shared.fileSystem() + ") has fixed permissions that chmod cannot change: "
                            + "keep it on one that has its own");
                log.log(Json.obj("event", "warning", "option", secret[0], "file", secret[1], "detail", why), "alang: " + why + "\n");
            }
        }
        Frontend.Result r = cli.compile(src);
        if (!r.ok()) {
            log.log(Json.obj("event", "check_failed", "file", src.path, "errors", r.diags().errorCount(),
                    "warnings", r.diags().warningCount(), "diagnostics", r.diags().toJson()),
                r.diags().renderText() + "check failed: " + r.diags().errorCount() + " error(s)\n");
            return 1;
        }
        if (r.diags().warningCount() > 0) {
            log.log(Json.obj("event", "warnings", "file", src.path, "warnings", r.diags().warningCount(),
                "diagnostics", r.diags().toJson()), r.diags().renderText());
        }
        try (Watchdog watchdog = new Watchdog(cli.timeoutMillis)) {
            McpServer server = new McpServer(src, r.program(), cli.maxSteps, watchdog, cli.workers, cli.maxQueued);
            server.logTo(log);
            // A caller of the tools is not the operator: why a host command failed goes to the log, not to it.
            server.hosts(Hosts.load(cli.hostsFile, null, (fn, detail) -> server.withhold(
                Json.obj("event", "host_failure", "fn", fn, "detail", detail), "host fn `" + fn + "` failed: " + detail)));
            server.approve(cli.approve);
            if (skills != null) server.skills(skills);
            if (cli.watch) server.watch(new Reloader(r.program(), cli.maxStack), WATCH_MILLIS);
            // The built-in skill is in the jar and does not change: only directories of skills are watched.
            if (cli.watch && !cli.skillDirs.isEmpty()) server.watchSkills(new Skills.Watcher(cli.skillDirs, builtin));
            if (config == null) {
                server.observe(log.calls());
                log.log(Json.obj("event", "serving", "version", Main.VERSION, "file", src.path, "transport", "stdio",
                        "tools", server.toolCount(), "skills", server.skillCount(), "watch", cli.watch, "workers", cli.workers),
                    "alang: serving " + server.toolCount() + " tool(s)"
                        + (skills == null ? "" : " and " + server.skillCount() + " skill(s)") + " of " + src.path
                        + " over stdio" + (cli.watch ? ", watching its files" : "") + "\n");
                try {
                    server.serve(cli.in, cli.out);
                } catch (IOException e) {
                    log.log(Json.obj("event", "stdin_failed", "detail", e.getMessage()), "alang: cannot read stdin: " + e.getMessage() + "\n");
                    return 1;
                }
                log.log(Json.obj("event", "stopped"), "alang: stdin ended; stopped\n");
                return 0;
            }
            HttpTransport transport;
            try {
                transport = new HttpTransport(server, config, log);
            } catch (IllegalArgumentException e) {
                log.log(Json.obj("event", "start_failed", "detail", e.getMessage()), "alang: " + e.getMessage() + "\n");
                return 2;
            }
            try {
                transport.start();
            } catch (IOException e) {
                String why = "cannot listen on " + config.host() + ":" + config.port() + ": " + e.getMessage();
                log.log(Json.obj("event", "start_failed", "detail", why), "alang: " + why + "\n");
                transport.stop();
                return 1;
            }
            transport.stopOnShutdown();
            transport.await();
        }
        return 0;
    }

    /**
     * The skills of --skills, read once, at start, and with {@code builtin} the built-in one; skills a host would
     * refuse are a usage error.
     */
    Skills loadSkills(boolean builtin) {
        for (String d : cli.skillDirs) Main.requireDecodable(d);
        try {
            Skills s = Skills.load(cli.skillDirs, builtin);
            if (!cli.skillDirs.isEmpty() && s.count() == (builtin ? 1 : 0)) {
                throw new Main.UsageException("--skills: no skill in " + String.join(", ", cli.skillDirs) + ": a skill is a directory "
                    + "with a SKILL.md, which begins with YAML frontmatter that gives its name and description");
            }
            return s;
        } catch (Skills.InvalidException e) {
            throw new Main.UsageException("--skills: " + e.getMessage());
        }
    }

    /** The address --http names, [HOST:]PORT, and the token of --token-file, read once, at start. */
    HttpTransport.Config httpConfig() {
        String host = "127.0.0.1";
        String port = cli.http;
        int colon = cli.http.lastIndexOf(':');
        if (colon >= 0) {
            host = cli.http.substring(0, colon);
            port = cli.http.substring(colon + 1);
            if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
            if (host.isEmpty()) throw new Main.UsageException("--http takes [HOST:]PORT, found " + cli.http);
        }
        int p;
        try {
            p = Integer.parseInt(port);
        } catch (NumberFormatException e) {
            throw new Main.UsageException("--http takes [HOST:]PORT, found " + cli.http);
        }
        if (p < 0 || p > 65535) throw new Main.UsageException("--http: the port must be from 0 to 65535, found " + port);
        String token = null;
        if (cli.tokenFile != null) {
            try {
                String text = Files.readString(Path.of(cli.tokenFile), StandardCharsets.UTF_8);
                token = text.lines().findFirst().orElse("").strip();
            } catch (IOException | RuntimeException e) {
                throw new Main.UsageException("--token-file: cannot read " + cli.tokenFile + ": " + e.getMessage());
            }
            if (token.length() < 16) throw new Main.UsageException("--token-file: the token must be at least 16 characters");
        }
        return new HttpTransport.Config(host, p, token, List.copyOf(cli.allowOrigins), readOption("--tls-cert", cli.tlsCert),
            readOption("--tls-key", cli.tlsKey), cli.tlsPqOnly);
    }

    /**
     * Who other than its owner may read or change {@code file}, or null when no one may, or when its file system has
     * no POSIX permissions (Windows) to say. Only the permission bits are read: an access control list that lets
     * someone else in is not seen.
     */
    static Exposure exposure(Path file) {
        Set<PosixFilePermission> p;
        try {
            p = Files.getPosixFilePermissions(file);
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            return null;
        }
        String group = access(p.contains(PosixFilePermission.GROUP_READ), p.contains(PosixFilePermission.GROUP_WRITE));
        String others = access(p.contains(PosixFilePermission.OTHERS_READ), p.contains(PosixFilePermission.OTHERS_WRITE));
        if (group == null && others == null) return null;
        String who = group == null ? others + " by other users"
            : others == null ? group + " by its group"
            : group.equals(others) ? group + " by its group and other users"
            : group + " by its group and " + others + " by other users";
        boolean readable = p.contains(PosixFilePermission.GROUP_READ) || p.contains(PosixFilePermission.OTHERS_READ);
        String type;
        try {
            type = Files.getFileStore(file).type();
        } catch (IOException | RuntimeException e) {
            type = null;
        }
        return new Exposure(who, readable, type != null && FIXED_PERMISSIONS.contains(type) ? type : null);
    }

    static String access(boolean read, boolean write) {
        return read && write ? "read and changed" : read ? "read" : write ? "changed" : null;
    }

    /**
     * The path {@code file} as one argument of a POSIX shell command: as it is when nothing in it is special, else
     * quoted; never taken for an option.
     */
    static String shellQuote(String file) {
        String path = file.startsWith("-") ? "./" + file : file;
        if (!path.isEmpty() && path.matches("[A-Za-z0-9_@%+=:,./-]+")) return path;
        return "'" + path.replace("'", "'\\''") + "'";
    }

    /** The text of the file an option names, or null without the option. */
    static String readOption(String option, String file) {
        if (file == null) return null;
        try {
            // PEM is ASCII; Latin-1 reads any bytes, so a DER file is told it has no PEM block, not that it is not UTF-8.
            return Files.readString(Path.of(file), StandardCharsets.ISO_8859_1);
        } catch (IOException | RuntimeException e) {
            throw new Main.UsageException(option + ": cannot read " + file + ": " + e.getMessage());
        }
    }

    /** All of stdin as UTF-8 text, or null if it is not valid UTF-8. */
    String readStdinUtf8() {
        byte[] bytes;
        try {
            bytes = cli.in.readAllBytes();
        } catch (IOException e) {
            throw new Main.UsageException("cannot read stdin: " + e.getMessage());
        }
        return Utf8.decode(bytes);
    }

    int callError(Map<String, Object> j, String code, String message) {
        j.put("ok", false);
        j.put("error", Json.obj("code", code, "message", message));
        Main.line(cli.out, Json.write(j));
        return 1;
    }
}
