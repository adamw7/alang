package alang.cli;

import alang.ast.Ast.*;
import alang.diag.Source;
import alang.diag.Span;
import java.util.*;

/**
 * `alang doc`: the reference of a program's declarations, from their `///` comments and signatures as written. Tools come
 * first, as an agent sees them, then the functions, host fns, types and constants, each in the order of the file. Only the
 * declarations of the file given are documented; those of the files it imports are documented by running `doc` on them.
 */
final class ApiDocs {
    private ApiDocs() {}

    /** One documented declaration: its kind, name, signature as written, doc comment, and the parts it lists. */
    record Entry(String kind, String name, int line, String signature, String doc, List<Part> parts, List<String> notes) {
        Map<String, Object> json() {
            List<Object> ps = new ArrayList<>();
            for (Part p : parts) ps.add(alang.util.Json.obj("name", p.name, "type", p.type, "doc", p.doc));
            return alang.util.Json.obj("kind", kind, "name", name, "line", line, "signature", signature, "doc", doc,
                "parts", ps, "notes", notes);
        }
    }

    /** A parameter, field or variant: its name, its type (or payload) as written, and its doc comment. */
    record Part(String name, String type, String doc) {}

    private static final List<String> SECTIONS = List.of("tool", "fn", "host fn", "interface", "struct", "enum", "type", "const");
    private static final Map<String, String> TITLES = Map.of("tool", "Tools", "fn", "Functions", "host fn", "Host functions",
        "interface", "Interfaces", "struct", "Structs", "enum", "Enums", "type", "Types", "const", "Constants");

    /** The documented declarations of {@code source}, in the order of {@link #SECTIONS}, then of the file. */
    static List<Entry> entries(Program program, Source source) {
        List<Entry> out = new ArrayList<>();
        for (Item item : program.items) {
            if (item.builtin || item.span.file() != null && item.span.file() != source || !documented(item)) continue;
            Entry e = entry(item, source);
            if (e != null && item instanceof InterfaceDecl i) e.notes().addAll(impls(program, i, source));
            if (e != null) out.add(e);
        }
        out.sort(Comparator.comparingInt(e -> SECTIONS.indexOf(e.kind)));
        return out;
    }

    /** Whether a declaration is part of what the file offers: not a test, a private one or a constant the checker made. */
    private static boolean documented(Item item) {
        if (item instanceof TestDecl) return false;
        if (item instanceof ConstDecl c && (c.defaultOf != null || c.fieldOf != null)) return false;
        if (item instanceof FnDecl f && (f.origin != null || f.closure != null)) return false;
        return !item.priv;
    }

    private static Entry entry(Item item, Source src) {
        return switch (item) {
            case FnDecl f -> function(f, src);
            case StructDecl s -> {
                List<Part> parts = new ArrayList<>();
                for (Field f : s.fields) {
                    parts.add(new Part(f.name, text(src, f.typeRef.span()) + (f.def == null ? "" : " = " + text(src, f.def.span)), f.doc));
                }
                yield new Entry("struct", s.name, s.span.line(), "struct " + s.name + params(s.generics.params), s.doc, parts, List.of());
            }
            case EnumDecl e -> {
                List<Part> parts = new ArrayList<>();
                for (Variant v : e.variants) {
                    List<String> payload = new ArrayList<>();
                    for (TypeRef t : v.payloadRefs) payload.add(text(src, t.span()));
                    parts.add(new Part(v.name, payload.isEmpty() ? "" : "(" + String.join(", ", payload) + ")", v.doc));
                }
                yield new Entry("enum", e.name, e.span.line(), "enum " + e.name + params(e.generics.params), e.doc, parts, List.of());
            }
            case TypeAlias a -> new Entry("type", a.name, a.span.line(), "type " + a.name + params(a.generics.params) + " = "
                + (a.distinct ? "distinct " : "") + text(src, a.typeRef.span()), a.doc, List.of(), List.of());
            case ConstDecl c -> new Entry("const", c.name, c.span.line(), "const " + c.name + ": " + text(src, c.typeRef.span())
                + " = " + text(src, c.init.span), c.doc, List.of(), List.of());
            case InterfaceDecl i -> {
                List<Part> parts = new ArrayList<>();
                for (FnDecl op : i.ops) parts.add(new Part(op.name, signature(op, src), op.doc));
                yield new Entry("interface", i.name, i.span.line(), "interface " + i.name, i.doc, parts, new ArrayList<>());
            }
            default -> null;
        };
    }

    /** "impl for Item: cost = item_cost, label = item_label", for each impl of {@code i} in the program. */
    private static List<String> impls(Program program, InterfaceDecl i, Source src) {
        List<String> out = new ArrayList<>();
        for (Item item : program.items) {
            if (!(item instanceof ImplDecl d) || d.iface != i) continue;
            List<String> bound = new ArrayList<>();
            for (ImplBinding b : d.bindings) bound.add(b.op() + " = " + b.fn());
            out.add("impl for " + text(src, d.forRef.span()) + ": " + String.join(", ", bound));
        }
        return out;
    }

    private static Entry function(FnDecl f, Source src) {
        List<Part> parts = new ArrayList<>();
        for (Param p : f.params) {
            parts.add(new Part(p.name(), (p.mut() ? "mut " : "") + untrustedMark(p) + text(src, p.typeRef().span())
                + (p.def() == null ? "" : " = " + text(src, p.def().span)), p.doc()));
        }
        List<String> notes = new ArrayList<>();
        for (String r : f.requiresText) notes.add("requires " + r);
        for (String e : f.ensuresText) notes.add("ensures " + e);
        if (f.uses != null) {
            List<String> listed = new ArrayList<>();
            for (UsedFn u : f.uses) listed.add(u.qualifier() == null ? u.name() : u.qualifier() + "." + u.name());
            notes.add("uses " + String.join(", ", listed));
        }
        for (Expr l : f.limits) notes.add("limit " + text(src, l.span));
        if (f.confirm != null) notes.add("confirm: the person approves each call");
        if (f.tool) {
            List<String> hosts = ToolDefinitions.hostFns(f).stream().map(h -> h.name).toList();
            if (!hosts.isEmpty()) notes.add("asks the host: " + String.join(", ", hosts));
            if (f.untrustedResultFrom != null) notes.add("its result may hold untrusted text from " + f.untrustedResultFrom);
        }
        String kind = f.tool ? "tool" : f.host ? "host fn" : "fn";
        return new Entry(kind, f.name, f.span.line(), signature(f, src), f.doc, parts, notes);
    }

    /** `tool fn name<T>(a: T, b: str[8] = "x") -> R`, the types as written. */
    static String signature(FnDecl f, Source src) {
        StringBuilder sb = new StringBuilder(f.tool ? "tool fn " : f.host ? "host fn " : "fn ");
        sb.append(f.name);
        List<String> tps = new ArrayList<>(f.capacityParams);
        for (int i = 0; i < f.typeParams.size(); i++) {
            List<String> bound = i < f.bounds.size() ? f.bounds.get(i) : List.of();
            tps.add(f.typeParams.get(i) + (bound.isEmpty() ? "" : ": " + String.join(" + ", bound)));
        }
        if (!tps.isEmpty()) {
            List<String> shown = new ArrayList<>();
            shown.addAll(tps);
            sb.append('<').append(String.join(", ", shown)).append('>');
        }
        List<String> ps = new ArrayList<>();
        for (Param p : f.params) {
            ps.add(p.name() + ": " + (p.mut() ? "mut " : "") + untrustedMark(p) + text(src, p.typeRef().span())
                + (p.def() == null ? "" : " = " + text(src, p.def().span)));
        }
        sb.append('(').append(String.join(", ", ps)).append(')');
        if (f.retRef != null) sb.append(" -> ").append(f.untrustedReply == null ? "" : f.replySource.isEmpty() ? "untrusted " : "untrusted<" + f.replySource + "> ").append(text(src, f.retRef.span()));
        return sb.toString();
    }

    /** "untrusted ", "untrusted<web, email> " or "", as the parameter is marked. */
    private static String untrustedMark(Param p) {
        if (!p.untrusted()) return "";
        return p.sources().isEmpty() ? "untrusted " : "untrusted<" + String.join(", ", p.sources()) + "> ";
    }

    private static String params(List<String> ps) {
        return ps.isEmpty() ? "" : "<" + String.join(", ", ps) + ">";
    }

    private static String text(Source main, Span s) {
        Source file = s.file() != null ? s.file() : main;
        return file.text(s).replaceAll("\\s+", " ").strip();
    }

    /** The reference as Markdown: a heading per section, and per declaration its signature, comment and parts. */
    static String markdown(String title, List<Entry> entries) {
        StringBuilder sb = new StringBuilder("# ").append(title).append("\n");
        if (entries.isEmpty()) sb.append("\nNothing here is documented: the file declares no tool, function, type or constant.\n");
        String section = null;
        for (Entry e : entries) {
            if (!e.kind.equals(section)) {
                section = e.kind;
                sb.append("\n## ").append(TITLES.get(section)).append("\n");
            }
            sb.append("\n### ").append(e.name).append("\n\n```alang\n").append(e.signature).append("\n```\n");
            if (!e.doc.isEmpty()) sb.append('\n').append(e.doc).append('\n');
            // A table only where it adds to the signature: a struct's fields, an enum's variants, or parts with comments.
            boolean described = e.parts.stream().anyMatch(p -> !p.doc.isEmpty());
            if (!e.parts.isEmpty() && (described || e.kind.equals("struct") || e.kind.equals("enum") || e.kind.equals("interface"))) {
                String head = switch (e.kind) {
                    case "struct" -> "| Field | Type | Description |";
                    case "enum" -> "| Variant | Payload | Description |";
                    case "interface" -> "| Function | Signature | Description |";
                    default -> "| Parameter | Type | Description |";
                };
                sb.append('\n').append(head).append("\n|---|---|---|\n");
                for (Part p : e.parts) {
                    sb.append("| `").append(p.name).append("` | ").append(p.type.isEmpty() ? "" : "`" + cell(p.type) + "`")
                        .append(" | ").append(cell(p.doc.replace('\n', ' '))).append(" |\n");
                }
            }
            if (!e.notes.isEmpty()) {
                sb.append('\n');
                for (String n : e.notes) sb.append("- ").append(cell(n.startsWith("requires ") || n.startsWith("ensures ")
                    ? n.substring(0, n.indexOf(' ')) + " `" + n.substring(n.indexOf(' ') + 1) + "`" : n)).append('\n');
            }
        }
        return sb.toString();
    }

    /** Text for a table cell: a `|` would end the cell. */
    private static String cell(String s) {
        return s.replace("|", "\\|");
    }
}
