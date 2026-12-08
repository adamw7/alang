package alang.cli;

import alang.ast.Ast.*;
import alang.check.Checker;
import alang.diag.Diagnostic;
import alang.diag.Source;
import alang.diag.Span;
import alang.types.Type;
import alang.util.Json;
import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;

/**
 * `alang lsp`: a Language Server Protocol server on stdin and stdout, for any editor that speaks LSP. Each open file is
 * checked as `alang check` checks it whenever it changes, and the server publishes its diagnostics, finds the
 * declaration of the name under the cursor, every place that names it, and renames it everywhere; it also lists a
 * file's declarations and describes a name on hover. Files a program imports are read from disk.
 */
final class LanguageServer {
    private static final int PARSE_ERROR = -32700;
    private static final int INVALID_PARAMS = -32602;
    private static final int METHOD_NOT_FOUND = -32601;
    private static final int REQUEST_FAILED = -32803;

    /** The words that are keywords everywhere, which a rename cannot give a name. */
    private static final Set<String> KEYWORDS = Set.of("fn", "let", "var", "const", "struct", "enum", "if", "else", "while",
        "for", "in", "match", "break", "continue", "return", "assert", "requires", "ensures", "mut", "and", "or", "not",
        "true", "false", "result");

    private final InputStream in;
    private final OutputStream out;
    private final Map<String, Analysis> docs = new HashMap<>();
    private boolean shutdown;

    /** A checked document: its program, if it parsed, the names in it, and the URI of each of its files. */
    private record Analysis(String uri, Source main, Frontend.Result result, SymbolIndex index, Set<String> published) {}

    LanguageServer(InputStream in, OutputStream out) {
        this.in = in;
        this.out = out;
    }

    /** Serves until `exit`: 0 after a `shutdown` request, 1 if the client exits or goes away without one. */
    int run() throws IOException {
        while (true) {
            byte[] body = read();
            if (body == null) return shutdown ? 0 : 1;
            Object message;
            try {
                message = Json.parse(new String(body, StandardCharsets.UTF_8));
            } catch (Json.ParseException e) {
                send(Json.obj("jsonrpc", "2.0", "id", null, "error", Json.obj("code", PARSE_ERROR, "message", e.getMessage())));
                continue;
            }
            if (!(message instanceof Map<?, ?> m) || !(m.get("method") instanceof String method)) continue;
            if (method.equals("exit")) return shutdown ? 0 : 1;
            Object id = m.get("id");
            Object params = m.get("params");
            try {
                Object result = handle(method, params instanceof Map<?, ?> p ? p : Map.of());
                if (m.containsKey("id")) send(Json.obj("jsonrpc", "2.0", "id", id, "result", result));
            } catch (Failure f) {
                if (m.containsKey("id")) send(Json.obj("jsonrpc", "2.0", "id", id, "error", Json.obj("code", f.code, "message", f.getMessage())));
            } catch (RuntimeException e) {
                if (m.containsKey("id")) {
                    send(Json.obj("jsonrpc", "2.0", "id", id, "error", Json.obj("code", REQUEST_FAILED, "message", "alang lsp failed: " + e)));
                }
            }
        }
    }

    private static final class Failure extends RuntimeException {
        private static final long serialVersionUID = 1L;
        final int code;

        Failure(int code, String message) {
            super(message, null, false, false);
            this.code = code;
        }
    }

    private Object handle(String method, Map<?, ?> p) {
        return switch (method) {
            case "initialize" -> Json.obj(
                "capabilities", Json.obj("textDocumentSync", Json.obj("openClose", true, "change", 1, "save", true),
                    "definitionProvider", true, "referencesProvider", true, "renameProvider", Json.obj("prepareProvider", true),
                    "documentSymbolProvider", true, "hoverProvider", true),
                "serverInfo", Json.obj("name", "alang", "version", Main.VERSION));
            case "shutdown" -> {
                shutdown = true;
                yield null;
            }
            case "textDocument/didOpen" -> {
                Map<?, ?> doc = map(p.get("textDocument"));
                analyze(string(doc.get("uri")), string(doc.get("text")));
                yield null;
            }
            case "textDocument/didChange" -> {
                String uri = string(map(p.get("textDocument")).get("uri"));
                if (p.get("contentChanges") instanceof List<?> changes && !changes.isEmpty()) {
                    analyze(uri, string(map(changes.get(changes.size() - 1)).get("text")));
                }
                yield null;
            }
            case "textDocument/didSave" -> {
                // A file it imports may be the one saved: check it again.
                for (Analysis a : List.copyOf(docs.values())) analyze(a.uri, a.main.text);
                yield null;
            }
            case "textDocument/didClose" -> {
                Analysis a = docs.remove(string(map(p.get("textDocument")).get("uri")));
                if (a != null) for (String u : a.published) publish(u, List.of());
                yield null;
            }
            case "textDocument/definition" -> definition(p);
            case "textDocument/references" -> references(p);
            case "textDocument/prepareRename" -> prepareRename(p);
            case "textDocument/rename" -> rename(p);
            case "textDocument/documentSymbol" -> symbols(p);
            case "textDocument/hover" -> hover(p);
            case "initialized", "$/cancelRequest", "$/setTrace", "workspace/didChangeConfiguration",
                 "workspace/didChangeWatchedFiles" -> null;
            default -> {
                if (method.startsWith("$/")) yield null;
                throw new Failure(METHOD_NOT_FOUND, "method not found: " + method);
            }
        };
    }

    // ------------------------------------------------------------------ analysis

    private void analyze(String uri, String text) {
        Source src = new Source(path(uri), text);
        Frontend.Result r = Frontend.compile(src, Checker.DEFAULT_MAX_STACK);
        SymbolIndex index = null;
        if (r.program() != null) {
            try {
                index = SymbolIndex.of(r.program());
            } catch (RuntimeException e) {
                index = null;  // a program the checker could not finish: no names, still the diagnostics
            }
        }
        Analysis old = docs.get(uri);
        Analysis a = new Analysis(uri, r.diags().source(), r, index, new HashSet<>());
        docs.put(uri, a);
        Map<String, List<Object>> byUri = new LinkedHashMap<>();
        byUri.put(uri, new ArrayList<>());
        for (Diagnostic d : r.diags().all()) {
            Span s = d.span();
            Source file = s == null || s.file() == null ? a.main : s.file();
            String u = uriOf(a, file);
            String message = d.message() + (d.hint() == null ? "" : "\nhint: " + d.hint());
            Map<String, Object> diag = Json.obj("range", range(file, s), "severity", d.code().isWarning() ? 2 : 1,
                "code", d.code().name(), "source", "alang", "message", message);
            byUri.computeIfAbsent(u, k -> new ArrayList<>()).add(diag);
        }
        for (Map.Entry<String, List<Object>> e : byUri.entrySet()) {
            publish(e.getKey(), e.getValue());
            a.published.add(e.getKey());
        }
        if (old != null) {
            for (String u : old.published) if (!a.published.contains(u)) publish(u, List.of());
        }
    }

    private void publish(String uri, List<Object> diagnostics) {
        send(Json.obj("jsonrpc", "2.0", "method", "textDocument/publishDiagnostics",
            "params", Json.obj("uri", uri, "diagnostics", diagnostics)));
    }

    /** The document of a request and the occurrence at its position, or null where no name is. */
    private record At(Analysis doc, SymbolIndex.Occurrence occurrence) {}

    private At at(Map<?, ?> p) {
        String uri = string(map(p.get("textDocument")).get("uri"));
        Analysis a = docs.get(uri);
        if (a == null) throw new Failure(INVALID_PARAMS, "the document " + uri + " is not open");
        if (a.index == null) return new At(a, null);
        Map<?, ?> pos = map(p.get("position"));
        int line = number(pos.get("line")) + 1;
        String text = a.main.line(line);
        int ch = Math.min(number(pos.get("character")), text.length());
        int col = text.codePointCount(0, ch) + 1;
        return new At(a, a.index.at(a.main, line, col));
    }

    private Object definition(Map<?, ?> p) {
        At at = at(p);
        if (at.occurrence == null) return null;
        Span d = at.doc.index.declaration(at.occurrence.symbol());
        return d == null ? null : location(at.doc, d);
    }

    private Object references(Map<?, ?> p) {
        At at = at(p);
        if (at.occurrence == null) return List.of();
        boolean decl = p.get("context") instanceof Map<?, ?> c && Boolean.TRUE.equals(c.get("includeDeclaration"));
        List<Object> out = new ArrayList<>();
        for (Span s : at.doc.index.references(at.occurrence.symbol(), decl)) out.add(location(at.doc, s));
        return out;
    }

    private Object prepareRename(Map<?, ?> p) {
        At at = at(p);
        if (at.occurrence == null || at.doc.index.declaration(at.occurrence.symbol()) == null) return null;
        Span s = at.occurrence.span();
        return Json.obj("range", range(s.file(), s), "placeholder", SymbolIndex.name(at.occurrence.symbol()));
    }

    private Object rename(Map<?, ?> p) {
        At at = at(p);
        String name = string(p.get("newName"));
        if (at.occurrence == null || at.doc.index.declaration(at.occurrence.symbol()) == null) {
            throw new Failure(REQUEST_FAILED, "there is no name of the program here to rename");
        }
        if (!name.matches("[A-Za-z_][A-Za-z0-9_]*") || KEYWORDS.contains(name)) {
            throw new Failure(REQUEST_FAILED, "`" + name + "` is not a name ALang allows");
        }
        if (at.doc.result.diags().hasErrors()) {
            throw new Failure(REQUEST_FAILED, "fix the errors `alang check` reports first: a rename needs every name resolved");
        }
        Map<String, List<Object>> changes = new LinkedHashMap<>();
        for (Span s : at.doc.index.references(at.occurrence.symbol(), true)) {
            changes.computeIfAbsent(uriOf(at.doc, s.file()), k -> new ArrayList<>()).add(Json.obj("range", range(s.file(), s), "newText", name));
        }
        return Json.obj("changes", changes);
    }

    private Object symbols(Map<?, ?> p) {
        String uri = string(map(p.get("textDocument")).get("uri"));
        Analysis a = docs.get(uri);
        if (a == null || a.result.program() == null) return List.of();
        List<Object> out = new ArrayList<>();
        for (Item item : a.result.program().items) {
            if (item.builtin || item.span == null || item.span.file() != a.main) continue;
            if (item instanceof ConstDecl c && (c.defaultOf != null || c.fieldOf != null)) continue;
            Span name = a.index == null ? null : a.index.declaration(item);
            Span sel = name != null ? name : item.span;
            List<Object> children = new ArrayList<>();
            int kind;
            String detail;
            switch (item) {
                case FnDecl f -> {
                    kind = 12;
                    detail = ApiDocs.signature(f, a.main);
                }
                case StructDecl s -> {
                    kind = 23;
                    detail = "struct";
                    for (Field f : s.fields) children.add(child(a, f, f.name, 8, f.type == null ? "" : f.type.toString()));
                }
                case EnumDecl e -> {
                    kind = 10;
                    detail = "enum";
                    for (Variant v : e.variants) children.add(child(a, v, v.name, 22, ""));
                }
                case ConstDecl c -> {
                    kind = 14;
                    detail = String.valueOf(c.type);
                }
                case TypeAlias t -> {
                    kind = 26;
                    detail = t.distinct ? "distinct type" : "type";
                }
                case TestDecl t -> {
                    kind = 6;
                    detail = "test";
                }
                case InterfaceDecl i -> {
                    kind = 11;
                    detail = "interface";
                    for (FnDecl op : i.ops) children.add(child(a, op, op.name, 12, ApiDocs.signature(op, a.main)));
                }
                default -> {
                    continue;
                }
            }
            String label = item instanceof TestDecl t ? "test \"" + t.name + "\"" : item.name;
            Map<String, Object> sym = Json.obj("name", label, "detail", detail, "kind", kind, "range", block(a.main, item.span, sel),
                "selectionRange", range(a.main, sel));
            if (!children.isEmpty()) sym.put("children", children);
            out.add(sym);
        }
        return out;
    }

    private Object child(Analysis a, Object symbol, String name, int kind, String detail) {
        Span s = a.index == null ? null : a.index.declaration(symbol);
        if (s == null) s = new Span(1, 1, 0, a.main);
        Map<String, Object> r = range(a.main, s);
        return Json.obj("name", name, "detail", detail, "kind", kind, "range", r, "selectionRange", r);
    }

    /** The range from the start of {@code item} to its name's end at least: an LSP range that holds the selection. */
    private static Map<String, Object> block(Source src, Span item, Span name) {
        Map<String, Object> start = range(src, item);
        Map<String, Object> end = range(src, name);
        return Json.obj("start", start.get("start"), "end", end.get("end"));
    }

    private Object hover(Map<?, ?> p) {
        At at = at(p);
        if (at.occurrence == null) return null;
        String text = describe(at.doc, at.occurrence.symbol());
        if (text == null) return null;
        Span s = at.occurrence.span();
        return Json.obj("contents", Json.obj("kind", "markdown", "value", text), "range", range(s.file(), s));
    }

    /** A name's declaration as code, then its doc comment. */
    private static String describe(Analysis a, Object symbol) {
        String code;
        String doc = "";
        switch (symbol) {
            case FnDecl f -> {
                Source src = f.span.file() != null ? f.span.file() : a.main;
                code = ApiDocs.signature(f, src);
                doc = f.doc;
            }
            case LocalVar v -> code = (v.mutable && !v.byRef ? "var " : "let ") + v.name + ": " + v.type;
            case ConstDecl c -> {
                code = "const " + c.name + ": " + c.type;
                doc = c.doc;
            }
            case StructDecl s -> {
                code = "struct " + s.name;
                doc = s.doc;
            }
            case EnumDecl e -> {
                code = "enum " + e.name;
                doc = e.doc;
            }
            case TypeAlias t -> {
                code = "type " + t.name + " = " + (t.distinct ? "distinct " : "") + (t.span.file() == null ? "" : t.span.file().text(t.typeRef.span()));
                doc = t.doc;
            }
            case Variant v -> {
                code = v.name + (v.payload.isEmpty() ? "" : "(" + String.join(", ", v.payload.stream().map(Type::toString).toList()) + ")");
                doc = v.doc;
            }
            case Field f -> {
                code = f.name + ": " + f.type;
                doc = f.doc;
            }
            case InterfaceDecl i -> {
                Source src = i.span.file() != null ? i.span.file() : a.main;
                StringBuilder sb = new StringBuilder("interface " + i.name + " {");
                for (FnDecl op : i.ops) sb.append("\n    ").append(ApiDocs.signature(op, src)).append(';');
                code = sb.append("\n}").toString();
                doc = i.doc;
            }
            default -> {
                return null;
            }
        }
        return "```alang\n" + code + "\n```" + (doc == null || doc.isEmpty() ? "" : "\n\n" + doc);
    }

    // ------------------------------------------------------------------ positions

    private Map<String, Object> location(Analysis a, Span s) {
        return Json.obj("uri", uriOf(a, s.file()), "range", range(s.file(), s));
    }

    /** The LSP range of a span: 0-based lines, characters in UTF-16 units. A span with no place is the file's start. */
    static Map<String, Object> range(Source src, Span s) {
        if (src == null || s == null || s.line() < 1) {
            return Json.obj("start", pos(0, 0), "end", pos(0, 0));
        }
        String line = src.line(s.line());
        int cps = line.codePointCount(0, line.length());
        int startCol = Math.min(Math.max(0, s.col() - 1), cps);
        int endCol = Math.min(startCol + Math.max(0, s.length()), cps);
        int start = line.offsetByCodePoints(0, startCol);
        int end = line.offsetByCodePoints(0, endCol);
        return Json.obj("start", pos(s.line() - 1, start), "end", pos(s.line() - 1, end));
    }

    private static Map<String, Object> pos(int line, int character) {
        return Json.obj("line", line, "character", character);
    }

    private static String uriOf(Analysis a, Source file) {
        if (file == null || file == a.main) return a.uri;
        return Path.of(file.path).toAbsolutePath().normalize().toUri().toString();
    }

    private static String path(String uri) {
        try {
            URI u = URI.create(uri);
            if ("file".equals(u.getScheme())) return Path.of(u).toString();
        } catch (IllegalArgumentException | java.nio.file.FileSystemNotFoundException e) {
            // not a file URI: its text as a name
        }
        return uri;
    }

    private static Map<?, ?> map(Object o) {
        if (o instanceof Map<?, ?> m) return m;
        throw new Failure(INVALID_PARAMS, "expected an object, found " + Json.write(o));
    }

    private static String string(Object o) {
        if (o instanceof String s) return s;
        throw new Failure(INVALID_PARAMS, "expected a string, found " + Json.write(o));
    }

    private static int number(Object o) {
        if (o instanceof Number n) return n.intValue();
        throw new Failure(INVALID_PARAMS, "expected a number, found " + Json.write(o));
    }

    // ------------------------------------------------------------------ framing

    /** The body of the next message, or null at the end of the input. */
    private byte[] read() throws IOException {
        int length = -1;
        StringBuilder header = new StringBuilder();
        while (true) {
            int b = in.read();
            if (b < 0) return null;
            if (b == '\n') {
                String h = header.toString().strip();
                header.setLength(0);
                if (h.isEmpty()) {
                    if (length >= 0) break;
                    continue;
                }
                int colon = h.indexOf(':');
                if (colon > 0 && h.substring(0, colon).strip().equalsIgnoreCase("Content-Length")) {
                    try {
                        length = Integer.parseInt(h.substring(colon + 1).strip());
                    } catch (NumberFormatException e) {
                        length = -1;
                    }
                }
            } else if (b != '\r') {
                header.append((char) b);
            }
        }
        return in.readNBytes(length);
    }

    private void send(Map<String, Object> message) {
        byte[] body = Json.write(message).getBytes(StandardCharsets.UTF_8);
        try {
            out.write(("Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(body);
            out.flush();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
