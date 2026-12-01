package alang.diag;

import alang.util.Json;
import java.util.*;

/**
 * Collects the diagnostics of a program and renders them for humans or machines. The program is the file
 * given on the command line, its {@link #source()}, and the files it imports, which {@link #addFile} adds
 * in the order they are read.
 */
public final class Diagnostics {
    private final Source source;
    private final List<Source> files = new ArrayList<>();
    private final List<Diagnostic> list = new ArrayList<>();

    public Diagnostics(Source source) {
        this.source = source;
        files.add(source);
    }

    /** The file given on the command line. */
    public Source source() {
        return source;
    }

    /** Adds an imported file; its diagnostics come after those of the files added before it. */
    public void addFile(Source file) {
        if (!files.contains(file)) files.add(file);
    }

    /** The program's files: the one given on the command line, then the imported ones in the order they were read. */
    public List<Source> files() {
        return List.copyOf(files);
    }

    public void error(Code code, Span span, String message) {
        add(code, span, message, null);
    }

    public void error(Code code, Span span, String message, String hint) {
        add(code, span, message, hint);
    }

    public void warning(Code code, Span span, String message, String hint) {
        add(code, span, message, hint);
    }

    /** An error or warning whose hint {@code fixes} carry out (see {@link Edit}). */
    public void fixable(Code code, Span span, String message, String hint, List<Edit> fixes) {
        add(code, span, message, hint, fixes);
    }

    public void add(Code code, Span span, String message, String hint) {
        add(code, span, message, hint, List.of());
    }

    public void add(Code code, Span span, String message, String hint, List<Edit> fixes) {
        // Suppress exact duplicates (same code at same place), which can come from error recovery.
        for (Diagnostic d : list) {
            if (d.code() == code && d.span().equals(span) && d.message().equals(message)) return;
        }
        list.add(new Diagnostic(code, message, span, hint, List.copyOf(fixes)));
    }

    /** A mark of how many diagnostics there are, for {@link #dropSince}. */
    public int mark() {
        return list.size();
    }

    /** Drops the diagnostics with {@code code} added since {@code mark}: ones another diagnostic says more about. */
    public void dropSince(int mark, Code code) {
        for (int i = list.size() - 1; i >= mark; i--) {
            if (list.get(i).code() == code) list.remove(i);
        }
    }

    /** As {@link #dropSince(int, Code)}, only those at {@code span}. */
    public void dropSince(int mark, Code code, Span span) {
        for (int i = list.size() - 1; i >= mark; i--) {
            if (list.get(i).code() == code && list.get(i).span().equals(span)) list.remove(i);
        }
    }

    /** How many diagnostics have fixes that `alang fix` can apply. */
    public int fixableCount() {
        return (int) list.stream().filter(d -> !d.fixes().isEmpty()).count();
    }

    public List<Diagnostic> all() {
        List<Diagnostic> sorted = new ArrayList<>(list);
        sorted.sort(Comparator.comparingInt((Diagnostic d) -> fileOrder(d.span()))
            .thenComparingInt(d -> d.span().line()).thenComparingInt(d -> d.span().col()));
        return sorted;
    }

    private int fileOrder(Span s) {
        int i = files.indexOf(s.file());
        return i < 0 ? 0 : i;
    }

    public boolean hasErrors() {
        return list.stream().anyMatch(Diagnostic::isError);
    }

    public int errorCount() {
        return (int) list.stream().filter(Diagnostic::isError).count();
    }

    public int warningCount() {
        return list.size() - errorCount();
    }

    /** Renders diagnostics in a rustc-like format with a source excerpt and caret. */
    public String renderText() {
        StringBuilder sb = new StringBuilder();
        for (Diagnostic d : all()) renderOne(sb, source, d);
        return sb.toString();
    }

    /** One diagnostic as text; it shows the file of its span, else {@code source}. */
    public static void renderOne(StringBuilder sb, Source source, Diagnostic d) {
        String kind = d.isError() ? "error" : "warning";
        sb.append(kind).append('[').append(d.code().name()).append("]: ").append(d.message()).append('\n');
        source = excerpt(sb, source, d.span());
        if (d.hint() != null) sb.append("  = hint: ").append(d.hint()).append('\n');
        if (!d.fixes().isEmpty()) {
            List<String> parts = new ArrayList<>();
            for (Edit e : d.fixes()) parts.add(e.describe(source));
            sb.append("  = fix: ").append(String.join(", then ", parts)).append('\n');
        }
        sb.append('\n');
    }

    /**
     * Where s is, for a diagnostic or a trap: its file (else {@code source}), line and column, the line itself, and a
     * marker under the span (tabs kept, columns counted in code points). Returns the source it shows.
     */
    public static Source excerpt(StringBuilder sb, Source source, Span s) {
        if (s.file() != null) source = s.file();
        if (s.line() > 0) {
            String lineNo = String.valueOf(s.line());
            String pad = " ".repeat(lineNo.length());
            sb.append(pad).append("--> ").append(source.path).append(':').append(s.line()).append(':').append(s.col()).append('\n');
            sb.append(pad).append(" |\n");
            sb.append(lineNo).append(" | ").append(source.line(s.line())).append('\n');
            sb.append(pad).append(" | ").append(source.caret(s)).append('\n');
        }
        return source;
    }

    public List<Object> toJson() {
        List<Object> out = new ArrayList<>();
        for (Diagnostic d : all()) out.add(toJson(source, d));
        return out;
    }

    /**
     * One diagnostic as JSON. The report around it names the file given on the command line once, so a
     * diagnostic in that file does not repeat it; one in an imported file has a "file" key, its path.
     */
    public static Map<String, Object> toJson(Source source, Diagnostic d) {
        Source file = d.span().file() == null ? source : d.span().file();
        Map<String, Object> j = Json.obj(
            "severity", d.isError() ? "error" : "warning",
            "code", d.code().name(),
            "title", d.code().title,
            "message", d.message());
        if (file != source) j.put("file", file.path);
        j.put("line", d.span().line());
        j.put("column", d.span().col());
        j.put("length", d.span().length());
        j.put("source_line", file.line(d.span().line()));
        j.put("hint", d.hint());
        if (!d.fixes().isEmpty()) {
            // The edits that make the hint's change: `alang fix` applies them, and so can a caller, in order.
            List<Object> edits = new ArrayList<>();
            for (Edit e : d.fixes()) {
                edits.add(Json.obj("line", e.span().line(), "column", e.span().col(), "length", e.span().length(),
                    "replacement", e.replacement()));
            }
            j.put("fix", edits);
        }
        return j;
    }
}
