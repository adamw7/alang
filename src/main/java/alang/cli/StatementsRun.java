package alang.cli;

import alang.ast.Ast.Stmt;
import alang.diag.Span;
import java.util.Set;

/**
 * Notes in a set the span of each statement a run starts, as `fuzz` and `cover` keep them. A statement started again,
 * as a loop's are on every iteration, is found in a small table of the statements noted already, each in a slot picked
 * by where it is, rather than hashed and looked up in the set each time; the set gets the same spans either way.
 */
final class StatementsRun {
    private final Set<Span> spans;
    private final Stmt[] noted = new Stmt[1024];

    StatementsRun(Set<Span> spans) {
        this.spans = spans;
    }

    /** Adds the span of {@code s} to the set: whether it was not there before. */
    boolean add(Stmt s) {
        Span at = s.span;
        int slot = (at.line() * 31 + at.col()) & (noted.length - 1);
        if (noted[slot] == s) return false;
        noted[slot] = s;
        return spans.add(at);
    }
}
