package alang.cli;

import alang.ast.Ast.*;
import alang.diag.Source;
import alang.diag.Span;
import alang.interp.Debugger;
import alang.interp.Frame;
import alang.interp.Trap;
import java.util.*;

/**
 * `alang cover`: which statements of a program's functions its tests run. A statement counts once it starts; a block (a
 * branch of an `if`, an arm of a `match`, the body of a loop, the else block of a `let`) counts once its first statement
 * starts, so an empty block is neither run nor missed. A generic function's copies share its statements: a statement runs
 * when it runs in any of them. Tests are what runs, not what is measured.
 */
final class CoverReport implements Debugger {
    /** Where each statement that started begins: a statement's span, the same in every copy of a generic function. */
    private final Set<Span> run = new HashSet<>();

    @Override
    public void statement(Stmt s, boolean lineStart, Frame top, int depth) {
        run.add(s.span);
    }

    @Override
    public void trap(Trap t, List<Frame> stack) {}

    /** What one file has: its statements and blocks, and which of them ran. */
    static final class FileCover {
        final Source file;
        final List<Span> statements = new ArrayList<>();
        final List<Span> blocks = new ArrayList<>();
        int statementsRun;
        int blocksRun;
        /** The lines with a statement and none of whose statements ran, in order. */
        final TreeSet<Integer> missedLines = new TreeSet<>();

        FileCover(Source file) {
            this.file = file;
        }

        double percent() {
            return statements.isEmpty() ? 100.0 : 100.0 * statementsRun / statements.size();
        }
    }

    /** The coverage of each file of the program that has a function with a body, the main file first. */
    List<FileCover> files(Program program, Source main) {
        Map<Source, FileCover> byFile = new LinkedHashMap<>();
        byFile.put(main, new FileCover(main));
        for (Item item : program.items) {
            if (!(item instanceof FnDecl f) || f.host || f.builtin) continue;
            Source file = f.span.file() != null ? f.span.file() : main;
            FileCover fc = byFile.computeIfAbsent(file, FileCover::new);
            walk(f.body, fc, false);
        }
        for (FileCover fc : byFile.values()) {
            Set<Integer> ranOn = new HashSet<>();
            Set<Integer> lines = new TreeSet<>();
            for (Span s : fc.statements) {
                lines.add(s.line());
                if (run.contains(s)) {
                    fc.statementsRun++;
                    ranOn.add(s.line());
                }
            }
            for (int line : lines) {
                if (!ranOn.contains(line)) fc.missedLines.add(line);
            }
            for (Span b : fc.blocks) {
                if (run.contains(b)) fc.blocksRun++;
            }
        }
        List<FileCover> out = new ArrayList<>();
        for (FileCover fc : byFile.values()) {
            if (!fc.statements.isEmpty() || fc.file == main) out.add(fc);
        }
        return out;
    }

    /** Adds the statements of {@code b}, and of the blocks in them, to {@code fc}; a block that branches counts as one. */
    private static void walk(Block b, FileCover fc, boolean branch) {
        if (b == null || b.stmts().isEmpty()) return;
        if (branch) fc.blocks.add(b.stmts().get(0).span);
        for (Stmt s : b.stmts()) {
            fc.statements.add(s.span);
            switch (s) {
                case If i -> {
                    for (Block bl : i.blocks) walk(bl, fc, true);
                    walk(i.elseBlock, fc, true);
                }
                case While w -> walk(w.body, fc, true);
                case For f -> walk(f.body, fc, true);
                case Match m -> {
                    for (Arm a : m.arms) walk(a.body(), fc, true);
                }
                case Destructure d -> {
                    walk(d.elseBlock, fc, true);
                    loopIn(d.init, fc);
                }
                case Let l -> loopIn(l.init, fc);
                case Assign a -> loopIn(a.value, fc);
                case Return r -> loopIn(r.value, fc);
                default -> {}
            }
        }
    }

    /** A loop that gives the value of a let, assignment or return: its body is a block of the function too. */
    private static void loopIn(Expr e, FileCover fc) {
        if (e instanceof LoopExpr l) {
            switch (l.loop) {
                case While w -> walk(w.body, fc, true);
                case For f -> walk(f.body, fc, true);
            }
        }
    }

    /** Lines as ranges: 3, 5-7, 12. */
    static String ranges(SortedSet<Integer> lines) {
        StringBuilder sb = new StringBuilder();
        Integer start = null;
        Integer prev = null;
        for (int l : lines) {
            if (prev != null && l == prev + 1) {
                prev = l;
                continue;
            }
            if (start != null) appendRange(sb, start, prev);
            start = l;
            prev = l;
        }
        if (start != null) appendRange(sb, start, prev);
        return sb.toString();
    }

    private static void appendRange(StringBuilder sb, int from, int to) {
        if (!sb.isEmpty()) sb.append(", ");
        sb.append(from);
        if (to > from) sb.append('-').append(to);
    }

    /** A percentage with one decimal, as the report shows it: 87.5. */
    static String percent(double p) {
        return String.format(Locale.ROOT, "%.1f", p);
    }
}
