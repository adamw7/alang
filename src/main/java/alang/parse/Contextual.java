package alang.parse;

import alang.parser.ALangLexer;
import java.util.Set;

/**
 * The words that are keywords in some places and names in others (the grammar's {@code identifier} rule lists them):
 * `limit`, `test`, `traps`, `prints`, ... One list, which the formatter, the nesting check and the syntax-error hints
 * share, so that a new contextual keyword is added in one place.
 */
final class Contextual {
    private Contextual() {}

    private static final Set<Integer> TOKENS = Set.of(ALangLexer.LIMIT, ALangLexer.TEST, ALangLexer.TOOL, ALangLexer.HOST,
        ALangLexer.WITH, ALangLexer.IMPORT, ALangLexer.STEP, ALangLexer.REV, ALangLexer.THEN, ALangLexer.MAP, ALangLexer.SET,
        ALangLexer.AS, ALangLexer.TRAPS, ALangLexer.PRINTS, ALangLexer.PRIV, ALangLexer.DISTINCT, ALangLexer.DEQUE, ALangLexer.USES, ALangLexer.CONFIRM, ALangLexer.UNTRUSTED, ALangLexer.TYPE,
        ALangLexer.INTERFACE, ALangLexer.IMPL);

    /** Whether token type {@code t} is a contextual keyword. */
    static boolean is(int t) {
        return TOKENS.contains(t);
    }
}
