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
 * The commands that work on a program's source as text or as C: `fmt`, `fix`, `build`, `doc` and `deps`. Part of
 * {@link Main}, which parses their options and reports their usage errors.
 */
final class SourceCommands {
    private final Main cli;

    SourceCommands(Main cli) {
        this.cli = cli;
    }

    int doc(Source src) {
        Frontend.Result r = cli.compile(src);
        Map<String, Object> j = Json.obj("ok", false, "file", src.path);
        if (!cli.report(r, j)) return cli.failCompile(r, j);
        List<ApiDocs.Entry> entries = ApiDocs.entries(r.program(), src);
        String text;
        if (cli.json) {
            List<Object> items = new ArrayList<>();
            for (ApiDocs.Entry e : entries) items.add(e.json());
            j.put("ok", true);
            j.put("items", items);
            text = Json.write(j) + "\n";
        } else {
            text = ApiDocs.markdown(Path.of(src.path).getFileName().toString(), entries);
        }
        if (cli.output == null) {
            cli.out.print(text);
            return 0;
        }
        try {
            Files.writeString(Path.of(cli.output), text, StandardCharsets.UTF_8);
        } catch (IOException e) {
            Main.line(cli.err, "alang: cannot write " + cli.output + ": " + e.getMessage());
            return 1;
        }
        return 0;
    }

    /** alang fmt: the file laid out by {@link alang.parse.Formatter}, printed, checked or written back. */
    int fmt(Source src) {
        if (cli.write && cli.checkOnly) throw new Main.UsageException("--write and --check cannot be used together");
        alang.diag.Diagnostics diags = new alang.diag.Diagnostics(src);
        String formatted = alang.parse.Formatter.format(src, diags);
        if (formatted == null) {
            cli.err.print(diags.renderText());
            Main.line(cli.err, "fmt failed: " + diags.errorCount() + " syntax error(s); nothing was changed");
            return 1;
        }
        boolean same = formatted.equals(src.text);
        if (cli.checkOnly) {
            if (same) return 0;
            Main.line(cli.err, src.path + " is not formatted; run: alang fmt " + src.path + " --write");
            return 1;
        }
        if (!cli.write) {
            cli.out.print(formatted);
            return 0;
        }
        if (same) return 0;
        try {
            Files.writeString(Path.of(cli.positional.get(0)), formatted, StandardCharsets.UTF_8);
        } catch (IOException e) {
            Main.line(cli.err, "alang: cannot write " + src.path + ": " + e.getMessage());
            return 1;
        }
        Main.line(cli.out, "formatted " + src.path);
        return 0;
    }

    /**
     * `alang deps`: the packages of the manifest nearest to the program, each with its directory, version and
     * whether its files match the sha256 pinned for it; with --lock, pins those that are unpinned or changed.
     */
    int deps() {
        if (cli.positional.size() != 1) throw new Main.UsageException("usage: alang deps <file.al> [--lock] [--json]");
        String main = cli.positional.get(0);
        if (!Files.isRegularFile(Path.of(main))) throw new Main.UsageException("file not found: " + main);
        Packages.Manifest m = Packages.nearest(main, null);
        if (m == null) {
            if (cli.json) {
                Main.line(cli.out, Json.write(Json.obj("ok", true, "manifest", null, "packages", List.of())));
            } else {
                Main.line(cli.out, "no " + Packages.MANIFEST + " beside " + main + " or above it: the program uses no packages");
            }
            return 0;
        }
        if (m.error() != null) {
            String message = "invalid " + m.file() + ": " + m.error();
            if (cli.json) {
                Main.line(cli.out, Json.write(Json.obj("ok", false, "manifest", m.file(), "error", message)));
            } else {
                Main.line(cli.err, "error[E0705]: " + message);
            }
            return 1;
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, String> pins = new LinkedHashMap<>();
        for (Packages.Dependency d : m.deps().values()) {
            String dir = m.dirOf(d);
            if (dir.isEmpty()) dir = ".";
            String version = null;
            String hash = null;
            String status;
            if (!Files.isDirectory(Path.of(dir))) {
                status = "missing";
            } else {
                Packages.Manifest own = Files.isRegularFile(Path.of(dir, Packages.MANIFEST)) ? Packages.read(dir + "/" + Packages.MANIFEST) : null;
                if (own != null) version = own.version();
                try {
                    hash = Packages.hash(dir);
                } catch (IOException | UncheckedIOException e) {
                    status = "unreadable";
                    rows.add(Json.obj("name", d.name(), "path", dir, "version", version, "pinned", d.sha256(), "sha256", null,
                        "status", status));
                    continue;
                }
                status = d.sha256() == null ? "unpinned" : d.sha256().equals(hash) ? "ok" : "changed";
                if (cli.lock && !status.equals("ok")) {
                    pins.put(d.name(), hash);
                    status = "locked";
                }
            }
            rows.add(Json.obj("name", d.name(), "path", dir, "version", version, "pinned", cli.lock && pins.containsKey(d.name()) ? hash
                : d.sha256(), "sha256", hash, "status", status));
        }
        if (!pins.isEmpty()) {
            try {
                Files.writeString(Path.of(m.file()), Packages.withPins(m, pins), StandardCharsets.UTF_8);
            } catch (IOException e) {
                Main.line(cli.err, "alang: cannot write " + m.file() + ": " + e.getMessage());
                return 1;
            }
        }
        boolean ok = rows.stream().allMatch(r -> r.get("status").equals("ok") || r.get("status").equals("locked"));
        if (cli.json) {
            Main.line(cli.out, Json.write(Json.obj("ok", ok, "manifest", m.file(), "packages", rows)));
        } else {
            Main.line(cli.out, m.file() + (m.deps().isEmpty() ? ": no dependencies" : ""));
            for (Map<String, Object> r : rows) {
                String version = r.get("version") == null ? "" : " " + r.get("version");
                String note = switch ((String) r.get("status")) {
                    case "ok" -> "ok";
                    case "locked" -> "pinned to " + r.get("sha256");
                    case "unpinned" -> "not pinned; run: alang deps " + main + " --lock";
                    case "changed" -> "files changed since pinned (sha256 now " + r.get("sha256") + "); restore them, or run: alang deps "
                        + main + " --lock";
                    case "missing" -> "missing: vendor it in " + r.get("path") + "; the toolchain never downloads";
                    default -> "cannot read " + r.get("path");
                };
                Main.line(cli.out, "  " + r.get("name") + version + "  " + r.get("path") + "  " + note);
            }
        }
        return ok ? 0 : 1;
    }

    int fix(Source src) {
        Fixer.Outcome o = Fixer.run(src, cli::compile);
        Frontend.Result r = o.result();
        boolean changed = !o.text().equals(src.text);
        if (cli.write && changed) {
            try {
                Files.writeString(Path.of(cli.positional.get(0)), o.text(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                Main.line(cli.err, "alang: cannot write " + src.path + ": " + e.getMessage());
                return 1;
            }
        }
        if (cli.json) {
            Map<String, Object> j = Json.obj("ok", r.ok(), "file", src.path);
            List<Object> fixed = new ArrayList<>();
            for (Fixer.Fixed f : o.fixed()) {
                Map<String, Object> one = alang.diag.Diagnostics.toJson(src, f.diagnostic());
                one.put("description", f.description());
                fixed.add(one);
            }
            j.put("fixed", fixed);
            j.put("written", cli.write && changed);
            j.put("diagnostics", r.diags().toJson());
            if (!cli.write) j.put("source", o.text());
            Main.line(cli.out, Json.write(j));
            return r.ok() ? 0 : 1;
        }
        if (!cli.write) cli.out.print(o.text());
        PrintStream log = cli.write ? cli.out : cli.err;
        for (Fixer.Fixed f : o.fixed()) {
            alang.diag.Diagnostic d = f.diagnostic();
            Main.line(log, "fixed[" + d.code().name() + "] " + src.path + ":" + d.span().line() + ":" + d.span().col() + ": "
                + f.description());
        }
        if (cli.write) Main.line(cli.out, changed ? "wrote " + src.path + ": " + o.fixed().size() + " fix(es)" : src.path + ": nothing to fix");
        cli.err.print(r.diags().renderText());
        if (!r.ok()) {
            Main.line(cli.err, "fix: " + r.diags().errorCount() + " error(s) remain" + (r.diags().fixableCount() > 0 ? "" : " without a mechanical fix")
                + "; their hints say what to change");
            return 1;
        }
        return 0;
    }

    int build(Source src) {
        Frontend.Result r = cli.compile(src);
        if (!r.ok()) {
            cli.err.print(r.diags().renderText());
            Main.line(cli.err, "check failed: " + r.diags().errorCount() + " error(s)");
            return 1;
        }
        if (r.program().function("main") == null) {
            Main.line(cli.err, "alang: " + src.path + " has no `fn main()`; the C backend builds executables");
            return 1;
        }
        String c = CGen.generate(r.program());
        if (cli.output == null) {
            cli.out.print(c);
            return 0;
        }
        try {
            Files.writeString(Path.of(cli.output), c, StandardCharsets.UTF_8);
        } catch (IOException e) {
            Main.line(cli.err, "alang: cannot write " + cli.output + ": " + e.getMessage());
            return 1;
        }
        Main.line(cli.out, "wrote " + cli.output + " (compile with: cc -std=c99 -O2 " + cli.output + " -lm)");
        return 0;
    }
}
