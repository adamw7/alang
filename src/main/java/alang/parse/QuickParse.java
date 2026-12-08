package alang.parse;

import static alang.parser.ALangLexer.*;

import alang.parser.ALangParser;
import org.antlr.v4.runtime.*;
import org.antlr.v4.runtime.atn.*;
import org.antlr.v4.runtime.misc.ParseCancellationException;

/**
 * The first of two passes that parse a file: fast, and for a file without a syntax error, the whole parse.
 *
 * <p>Most of the time a command such as `check` or `run` takes on a small program goes to the parser predicting
 * which alternative of a rule comes next, in a JVM that has not compiled the parser yet. Two decisions cost most:
 * which alternative of {@code expression} (an `if`, a `match`, a chain of `&`, `|` or `^`, a shift, or {@code logic})
 * and which of {@code logic} (a chain of `and`, of `or`, or neither). Their alternatives start alike, so ANTLR looks
 * ahead past the whole first operand, often the whole expression, through each call and index in it. Here a scan of
 * the tokens at the operand's own depth, which stops at the first operator, decides them instead; the other
 * decisions are predicted in SLL mode, which never looks at the rule's callers, and the first syntax error ends the
 * pass.
 *
 * <p>Where the pass fails, {@link Parser#parse} parses the file again in the full LL mode with the error strategy
 * and listener that word the diagnostic, so a file with a syntax error gets the diagnostic it always did. Where the
 * pass succeeds, its tree is the one the full parse makes: each alternative of the two decisions needs a token after
 * the first operand that the others cannot have there (or none of those tokens), so a wrong guess fails rather than
 * parsing the file another way; and SLL agrees with LL wherever it finds a parse (ANTLR's two-stage parsing).
 * ParserTest checks the trees agree, and that the pass succeeds on the example programs.
 */
final class QuickParse {
    private QuickParse() {}

    /** The decisions the scan makes: the first of the rules expression and logic, which picks their alternative. */
    private static final int EXPRESSION = firstDecision(ALangParser.RULE_expression);
    private static final int LOGIC = firstDecision(ALangParser.RULE_logic);

    // The alternatives, numbered in the order grammar/ALang.g4 lists them.
    private static final int IF_EXPR = 1, MATCH_EXPR = 2, BIT_AND = 3, BIT_OR = 4, BIT_XOR = 5, SHIFT = 6, LOGIC_EXPR = 7;
    private static final int AND_CHAIN = 1, OR_CHAIN = 2, SINGLE_LOGIC = 3;

    /** How far a scan looks before it leaves the decision to ANTLR: further than any expression a person writes. */
    private static final int MAX_SCAN = 4096;

    private static int firstDecision(int rule) {
        return ((DecisionState) ALangParser._ATN.ruleToStartState[rule].transition(0).target).decision;
    }

    /** The tree of the file whose tokens are filled in {@code tokens}, or null at its first syntax error. */
    static ALangParser.ProgramContext parse(CommonTokenStream tokens) {
        ALangParser parser = new ALangParser(tokens);
        parser.removeErrorListeners();
        parser.setInterpreter(new Simulator(parser));
        parser.setErrorHandler(new BailErrorStrategy());
        try {
            return parser.program();
        } catch (ParseCancellationException e) {
            return null;
        }
    }

    /** SLL prediction, but for the two decisions the scan makes. It shares the parser's cache of predictions. */
    private static final class Simulator extends ParserATNSimulator {
        Simulator(ALangParser parser) {
            super(parser, parser.getATN(), parser.getInterpreter().decisionToDFA, parser.getInterpreter().getSharedContextCache());
            setPredictionMode(PredictionMode.SLL);
        }

        @Override
        public int adaptivePredict(TokenStream input, int decision, ParserRuleContext outerContext) {
            int alt = decision == EXPRESSION ? expressionAlt(input) : decision == LOGIC ? logicAlt(input) : 0;
            return alt > 0 ? alt : super.adaptivePredict(input, decision, outerContext);
        }
    }

    /**
     * The alternative of expression that starts at the next token: by its first token, or else by the token after its
     * first operand (a unary: `-` and `~`, then a name, a literal or a bracketed group, with fields, indexes, calls and
     * `?` after it). 0 to leave it to ANTLR.
     */
    static int expressionAlt(TokenStream in) {
        int i = in.index();
        int t = in.get(i).getType();
        if (t == IF) return IF_EXPR;
        if (t == MATCH) return MATCH_EXPR;
        while (t == MINUS || t == TILDE) t = in.get(++i).getType();
        for (int n = 0; ; n++) {
            if (n == MAX_SCAN) return 0;
            if (t == LPAREN || t == LBRACK) {
                i = pastGroup(in, i);
                if (i < 0) return 0;
            } else if (inOperand(t)) {
                i++;
            } else {
                break;
            }
            t = in.get(i).getType();
        }
        return switch (t) {
            case AMP -> BIT_AND;
            case PIPE -> BIT_OR;
            case CARET -> BIT_XOR;
            case SHL, SHR -> SHIFT;
            default -> LOGIC_EXPR;
        };
    }

    /**
     * The alternative of logic that starts at the next token: by the first `and` or `or` at its own depth, before
     * anything that cannot be in an operand of one (a comparison, `not` before it). 0 to leave it to ANTLR.
     */
    static int logicAlt(TokenStream in) {
        int i = in.index();
        for (int n = 0; n < MAX_SCAN; n++) {
            int t = in.get(i).getType();
            switch (t) {
                case AND -> {
                    return AND_CHAIN;
                }
                case OR -> {
                    return OR_CHAIN;
                }
                case LPAREN, LBRACK -> {
                    i = pastGroup(in, i);
                    if (i < 0) return 0;
                }
                case NOT, MINUS, TILDE, PLUS, STAR, SLASH, PERCENT, EQ, NEQ, LT, LE, GT, GE -> i++;
                default -> {
                    if (!inOperand(t)) return SINGLE_LOGIC;
                    i++;
                }
            }
        }
        return 0;
    }

    /** Whether a token may be in an operand outside its brackets: a name, a literal, a type, `.` or `?`. */
    private static boolean inOperand(int t) {
        return switch (t) {
            case IDENT, INT_LIT, FLOAT_LIT, STRING_LIT, CHAR_LIT, TRUE, FALSE, DOT, QUESTION,
                 // The contextual keywords, which may be names (the rule identifier).
                 TYPE, LIMIT, TEST, TOOL, HOST, WITH, IMPORT, STEP, REV, THEN, MAP, SET, AS, TRAPS, PRINTS, PRIV,
                 DISTINCT, DEQUE, USES, CONFIRM, UNTRUSTED, INTERFACE, IMPL -> true;
            // The names of types, which start a conversion (`i64(x)`, `str[8](s)`) or a constant (`i64.MAX`).
            default -> t >= BOOL && t <= LIST;
        };
    }

    /** The index after the bracketed group that opens at {@code i}, or -1 if it does not close. */
    private static int pastGroup(TokenStream in, int i) {
        int depth = 0;
        for (int n = 0; n < MAX_SCAN; n++, i++) {
            switch (in.get(i).getType()) {
                case LPAREN, LBRACK, LBRACE -> depth++;
                case RPAREN, RBRACK, RBRACE -> {
                    if (--depth == 0) return i + 1;
                }
                case Token.EOF -> {
                    return -1;
                }
                default -> { }
            }
        }
        return -1;
    }
}
