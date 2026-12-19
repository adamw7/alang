package alang;

import static org.junit.jupiter.api.Assertions.*;

import alang.ast.Builtin;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.*;
import org.junit.jupiter.api.Test;

/**
 * Every builtin is complete. A builtin is one {@link Builtin} constant (its name, signature, documentation and
 * purity) and one implementation in each backend, each in a class named BuiltinCalls: alang.check's checks a call
 * and gives its type, alang.interp's runs it, and alang.cgen's compiles it to C. A builtin one of them lacks fails
 * only when a program calls it, so these tests list what each builtin still needs instead.
 */
class BuiltinsTest {
    /** The backends, each with its BuiltinCalls. */
    private static final List<String> BACKENDS = List.of("check", "interp", "cgen");

    /** Builtins that only a `for` loop takes (`for w in windows(xs, 2)`), which runs them: no call reaches BuiltinCalls. */
    private static final Set<Builtin> LOOP_ONLY = EnumSet.of(Builtin.WINDOWS, Builtin.CHUNKS);

    /** A case label of enum constants: `case PUSH, POP ->`. */
    private static final Pattern CASE = Pattern.compile("\\bcase ((?:[A-Z][A-Z0-9_]*\\s*,\\s*)*[A-Z][A-Z0-9_]*)\\s*(?:->|:)");

    private static Set<String> caseLabels(String backend) {
        String source = Harness.read(Harness.ROOT.resolve("src/main/java/alang/" + backend + "/BuiltinCalls.java"));
        Set<String> labels = new HashSet<>();
        Matcher m = CASE.matcher(source);
        while (m.find()) {
            for (String label : m.group(1).split(",")) labels.add(label.strip());
        }
        return labels;
    }

    @Test
    void every_builtin_is_checked_run_and_compiled() {
        List<String> missing = new ArrayList<>();
        for (String backend : BACKENDS) {
            Set<String> labels = caseLabels(backend);
            for (Builtin b : Builtin.values()) {
                if (labels.contains(b.name()) || (LOOP_ONLY.contains(b) && !backend.equals("check"))) continue;
                missing.add(b.name + ": no case " + b.name() + " in src/main/java/alang/" + backend + "/BuiltinCalls.java");
            }
        }
        assertEquals(List.of(), missing);
    }

    /**
     * CBackendTest runs every program in tests/run on both backends and compares their output, so a builtin that one
     * of them calls is held to doing the same in C as in the interpreter.
     */
    @Test
    void every_builtin_is_called_by_a_program_that_both_backends_run() {
        StringBuilder code = new StringBuilder();
        for (Path p : Harness.files("tests/run", ".al")) {
            String text = Harness.read(p);
            if (text.contains("fn main(")) code.append(text.replaceAll("//[^\n]*", "")).append('\n');
        }
        List<String> uncalled = new ArrayList<>();
        for (Builtin b : Builtin.values()) {
            if (!Pattern.compile("(?<![\\w.])" + b.name + "\\s*\\(").matcher(code).find()) {
                uncalled.add(b.name + ": no program in tests/run with a fn main calls it");
            }
        }
        assertEquals(List.of(), uncalled);
    }

    /** An agent finds each builtin, as code, in the guide (AGENTS.md) or in the standard library reference it links to. */
    @Test
    void every_builtin_is_in_the_guide() {
        String guide = Harness.read(Harness.ROOT.resolve("AGENTS.md")) + Harness.read(Harness.ROOT.resolve("docs/STDLIB.md"));
        List<String> undocumented = new ArrayList<>();
        for (Builtin b : Builtin.values()) {
            if (!Pattern.compile("(?<![\\w.])" + b.name + "[`(]").matcher(guide).find()) {
                undocumented.add(b.name + ": in neither AGENTS.md nor docs/STDLIB.md");
            }
        }
        assertEquals(List.of(), undocumented);
    }

    /**
     * FunctionHints answers a call of a name that is no function, with what to call instead. A builtin's name never gets
     * there, so a hint under one is dead, and was most likely written before the builtin was added: its advice is stale.
     */
    @Test
    void no_function_hint_is_for_a_builtin() {
        String source = Harness.read(Harness.ROOT.resolve("src/main/java/alang/check/FunctionHints.java"));
        Matcher labels = Pattern.compile("case ((?:\"[^\"]+\"\\s*,?\\s*)+)->").matcher(source);
        List<String> dead = new ArrayList<>();
        while (labels.find()) {
            Matcher name = Pattern.compile("\"([^\"]+)\"").matcher(labels.group(1));
            while (name.find()) {
                if (Builtin.byName(name.group(1)) != null) dead.add(name.group(1) + ": a builtin, so its hint is never given");
            }
        }
        assertEquals(List.of(), dead);
    }
}
