package alang.api;

import alang.cli.*;
import alang.diag.Source;
import alang.util.Utf8;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.List;

/** The entry point: compiles ALang programs, and gives the toolchain's version and the guide for agents. */
public final class Alang {
    private Alang() {}

    /** The toolchain's version, e.g. "0.6.0". */
    public static String version() {
        return Main.VERSION;
    }

    /**
     * The files of the whole guide, in order: AGENTS.md, then the references it links to for the standard
     * library and for patterns. A skill reader opens the references when it needs them; a system prompt has
     * no links to follow, so {@link #agentsGuide} gives all three.
     */
    static final List<String> GUIDE_FILES = List.of("AGENTS.md", "docs/STDLIB.md", "docs/PATTERNS.md");

    /**
     * The guide to writing ALang that the jar carries, whole: AGENTS.md followed by docs/STDLIB.md and
     * docs/PATTERNS.md, which it links to. Put it in a model's system prompt so the model can write programs
     * that compile.
     */
    public static String agentsGuide() {
        StringBuilder guide = new StringBuilder();
        for (String file : GUIDE_FILES) {
            try (InputStream in = Alang.class.getResourceAsStream("/alang/" + file)) {
                if (in == null) throw new IllegalStateException("the jar does not carry /alang/" + file);
                if (!guide.isEmpty()) guide.append('\n');
                guide.append(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return guide.toString();
    }

    /** Compiles the program in {@code file}, and the files it imports, with the default options. */
    public static Compilation compile(Path file) throws IOException {
        return compile(file, CompileOptions.defaults());
    }

    /**
     * Compiles the program in {@code file}. Its imports are read relative to it. Throws an IOException when
     * the file cannot be read, and an IllegalArgumentException when it is not UTF-8 text; a missing import is a
     * diagnostic instead.
     */
    public static Compilation compile(Path file, CompileOptions options) throws IOException {
        String text = Utf8.decode(Files.readAllBytes(file));
        if (text == null) throw new IllegalArgumentException(file + " is not UTF-8 text");
        return compile(file.toString(), text, options);
    }

    /** Compiles {@code text}, named {@code path} in diagnostics, with the default options. */
    public static Compilation compile(String path, String text) {
        return compile(path, text, CompileOptions.defaults());
    }

    /**
     * Compiles {@code text}, a program held in memory, named {@code path} in diagnostics. An import in it is read
     * from disk, relative to {@code path}; a program without imports touches no file.
     */
    public static Compilation compile(String path, String text, CompileOptions options) {
        if (path == null || text == null || options == null) throw new NullPointerException("path, text and options are required");
        Frontend.Result r = Frontend.compile(new Source(path, text), options.maxStackBytes());
        return new Compilation(r);
    }
}
