package alang.parse;

import alang.diag.*;
import alang.parser.*;
import java.util.*;
import org.antlr.v4.runtime.*;
import org.antlr.v4.runtime.InputMismatchException;
import org.antlr.v4.runtime.Parser;
import org.antlr.v4.runtime.misc.Interval;
import org.antlr.v4.runtime.misc.IntervalSet;

/**
 * Turns ANTLR syntax errors into a single, actionable diagnostic. Only the first syntax
 * error is reported: later ones are usually consequences of the first.
 */
final class SyntaxErrorListener extends BaseErrorListener {
    private final Diagnostics diags;
    private final Source file;
    private boolean reported;

    SyntaxErrorListener(Diagnostics diags, Source file) {
        this.diags = diags;
        this.file = file;
    }

    boolean hasError() {
        return reported;
    }

    @Override
    public void syntaxError(Recognizer<?, ?> recognizer, Object offendingSymbol, int line, int charPositionInLine,
                            String msg, RecognitionException e) {
        if (reported) return;
        reported = true;
        if (!(offendingSymbol instanceof Token tok) || !(recognizer instanceof Parser parser)) {
            diags.error(Code.E0001, new Span(line, charPositionInLine + 1, 1, file), msg);
            return;
        }
        IntervalSet expected = e != null ? e.getExpectedTokens() : parser.getExpectedTokens();
        TokenStream ts = parser.getInputStream();
        Token prev = previous(ts, tok);
        Token prev2 = prev == null ? null : previous(ts, prev);
        expected = letExpected(ts, tok, prev, expected);
        // `for (i = 0; i < n; i++)`: `(` starts a pattern, so the parser gets to `=` before it sees what is wrong.
        Token paren = cStyleFor(ts, tok);
        if (paren != null) {
            diags.error(Code.E0001, new Span(paren.getLine(), paren.getCharPositionInLine() + 1, 1, file),
                "unexpected '(', expected a name", FOR_LOOPS);
            return;
        }

        // `x--;` reads as x - -, so the parser stops at the `;`: the error belongs to the `--`, as it does to a `++`.
        Token dec = decrement(ts, tok);
        if (dec != null) {
            diags.fixable(Code.E0001, new Span(dec.getLine(), dec.getCharPositionInLine() + 1, 2, file),
                "unexpected '--', expected a statement or expression", "there is no -- operator; write `x -= 1;`",
                List.of(new Edit(new Span(dec.getLine(), dec.getCharPositionInLine() + 1, 2, file), " -= 1")));
            return;
        }

        String text = tok.getType() == Token.EOF ? "end of file"
            : tok.getType() == ALangLexer.ERROR_CHAR ? "character " + strayCharacter(tok.getText())
            : "'" + tok.getText() + "'";
        int len = tok.getType() == Token.EOF ? 1 : Math.max(1, Source.columns(tok.getText()));

        // A missing semicolon is reported at the end of the previous line, where it belongs.
        if (expected != null && expected.contains(ALangLexer.SEMI) && prev != null
            && (tok.getLine() > prev.getLine() || tok.getType() == Token.EOF) && tok.getType() != ALangLexer.SEMI) {
            Span at = new Span(prev.getLine(), prev.getCharPositionInLine() + 1, Math.max(1, Source.columns(prev.getText())), file);
            diags.fixable(Code.E0001, at, "missing ';' after '" + prev.getText() + "'",
                "every statement and const declaration ends with `;`", List.of(new Edit(after(prev), ";")));
            return;
        }

        String message;
        if (e instanceof NoViableAltException || e instanceof InputMismatchException || e == null) {
            message = "unexpected " + text;
            String exp = describe(expected);
            if (exp != null) message += ", expected " + exp;
        } else {
            message = msg;
        }
        String hint = hint(ts, tok, prev, prev2, expected);
        diags.fixable(Code.E0001, new Span(tok.getLine(), tok.getCharPositionInLine() + 1, len, file), message, hint,
            fixes(ts, tok, prev, expected));
    }

    // ------------------------------------------------------------------ fixes

    /**
     * The edits that fix the error at {@code tok} where the fix is mechanical, as its hint says: a habit from
     * another language with exactly one ALang spelling. None otherwise.
     */
    private List<Edit> fixes(TokenStream ts, Token tok, Token prev, IntervalSet expected) {
        int t = tok.getType();
        int p = prev == null ? -1 : prev.getType();
        Token next = next(ts, tok);
        // `} elif x {`: the error can come after `elif`, which parses as a name, at the token that follows it.
        if (elseIf(ts, prev)) return List.of(new Edit(span(prev), "else if"));
        // `1u8` is u8(1), `2i64` i64(2); `10L`, `1u` and `1.0f` lose the letters, and the literal takes its type from
        // where it is used.
        if (literalSuffix(tok, prev)) {
            Span both = new Span(prev.getLine(), prev.getCharPositionInLine() + 1, tok.getStopIndex() - prev.getStartIndex() + 1, file);
            String suffix = tok.getText();
            boolean typed = suffix.matches("[iu](8|16|32|64|128)|f32|f64");
            return List.of(new Edit(both, typed ? suffix + "(" + prev.getText() + ")" : prev.getText()));
        }
        switch (t) {
            case ALangLexer.AMPAMP -> {
                return List.of(new Edit(span(tok), spaced(prev, tok, next, "and")));
            }
            case ALangLexer.PIPEPIPE -> {
                return List.of(new Edit(span(tok), spaced(prev, tok, next, "or")));
            }
            case ALangLexer.BANG -> {
                // `!x` is `not x`, and `!a == b` is `not a == b`: for bools, (not a) == b and not (a == b) agree.
                if (next == null) return List.of();
                String before = prev != null && touches(prev, tok) && wordLike(prev.getType()) ? " " : "";
                return List.of(new Edit(span(tok), before + "not" + (touches(tok, next) ? " " : "")));
            }
            case ALangLexer.COLONCOLON -> {
                return List.of(new Edit(span(tok), "."));
            }
            case ALangLexer.PLUSPLUS -> {
                // `x++;`: the statement form only, where it is `x += 1;`.
                if (prev != null && endsPlace(p) && next != null && next.getType() == ALangLexer.SEMI) {
                    return List.of(new Edit(span(tok), " += 1"));
                }
                return List.of();
            }
            case ALangLexer.IDENT -> {
                return elseIf(ts, tok) ? List.of(new Edit(span(tok), "else if")) : List.of();
            }
            default -> { }
        }
        // 'abc', text in single quotes, lexes as a stray quote: it is the str "abc".
        if (t == ALangLexer.ERROR_CHAR && tok.getText().equals("'")) {
            for (int i = tok.getTokenIndex() + 1; i < ts.size(); i++) {
                Token q = ts.get(i);
                if (q.getType() == Token.EOF || q.getLine() != tok.getLine()) break;
                if (q.getType() != ALangLexer.ERROR_CHAR || !q.getText().equals("'")) continue;
                int col = tok.getCharPositionInLine() + 1;
                Span whole = new Span(tok.getLine(), col, q.getCharPositionInLine() + 1 - col + 1, file);
                String body = file.text(whole);
                body = body.substring(1, body.length() - 1);
                if (body.contains("\"") || body.contains("\\")) break;
                return List.of(new Edit(whole, "\"" + body + "\""));
            }
            return List.of();
        }
        if (expected == null) return List.of();
        // `let mut x` is `var x`.
        if (t == ALangLexer.MUT && p == ALangLexer.LET && prev.getLine() == tok.getLine()) {
            return List.of(new Edit(new Span(prev.getLine(), prev.getCharPositionInLine() + 1,
                tok.getStopIndex() - prev.getStartIndex() + 1, file), "var"));
        }
        // `a === b`, `a !== b`, `a <> b`: the two tokens become `==` or `!=`.
        if (equalityOperator(tok, prev, expected)) {
            Span both = new Span(prev.getLine(), prev.getCharPositionInLine() + 1, tok.getStopIndex() - prev.getStartIndex() + 1, file);
            return List.of(new Edit(both, p == ALangLexer.EQ ? "==" : "!="));
        }
        // `a and b or c` and `a or b and c`: parentheses that keep the meaning `and` has in C, Python or Rust, where it
        // binds tighter than `or`: (a and b) or c, a or (b and c).
        if ((t == ALangLexer.AND || t == ALangLexer.OR) && prev != null && expectsOperator(expected)) {
            Token first;
            Token last;
            if (t == ALangLexer.OR) {
                first = exprStart(ts, tok, false);
                last = prev;
            } else {
                first = exprStart(ts, tok, true);
                last = exprEnd(ts, tok);
            }
            if (first == null || last == null) return List.of();
            return List.of(new Edit(before(first), "("), new Edit(after(last), ")"));
        }
        // `Point { x: 1, y: 2 }` is Point(x: 1, y: 2): only where a field and `:` follow the brace.
        if (t == ALangLexer.LBRACE && p == ALangLexer.IDENT && Character.isUpperCase(prev.getText().charAt(0))
            && next != null && isNameLike(next.getType()) && next(ts, next) != null
            && next(ts, next).getType() == ALangLexer.COLON) {
            Token close = closer(ts, tok);
            if (close == null) return List.of();
            Token last = previous(ts, close);
            return List.of(new Edit(between(prev, tok, next), "("), new Edit(between(last, close, null), ")"));
        }
        return List.of();
    }

    /**
     * The first token of the expression that {@code tok} is in the middle of, scanning back to what cannot be part of
     * it at its own depth; with {@code afterOr}, the first token after the nearest `or` at that depth instead, if any.
     */
    private static Token exprStart(TokenStream ts, Token tok, boolean afterOr) {
        int depth = 0;
        Token first = null;
        for (int i = tok.getTokenIndex() - 1; i >= 0; i--) {
            Token t = ts.get(i);
            if (t.getChannel() != Token.DEFAULT_CHANNEL) continue;
            int k = t.getType();
            if (k == ALangLexer.RPAREN || k == ALangLexer.RBRACK) depth++;
            else if (k == ALangLexer.LPAREN || k == ALangLexer.LBRACK) {
                if (depth == 0) return first;
                depth--;
            } else if (depth == 0 && (endsExpression(k) || afterOr && k == ALangLexer.OR)) {
                return first;
            }
            first = t;
        }
        return first;
    }

    /** The last token of the operand chain that starts at {@code tok}'s operator: up to an `or` or the expression's end. */
    private static Token exprEnd(TokenStream ts, Token tok) {
        int depth = 0;
        Token last = null;
        for (int i = tok.getTokenIndex() + 1; i < ts.size(); i++) {
            Token t = ts.get(i);
            if (t.getType() == Token.EOF) return last;
            if (t.getChannel() != Token.DEFAULT_CHANNEL) continue;
            int k = t.getType();
            if (k == ALangLexer.LPAREN || k == ALangLexer.LBRACK) depth++;
            else if (k == ALangLexer.RPAREN || k == ALangLexer.RBRACK) {
                if (depth == 0) return last;
                depth--;
            } else if (depth == 0 && (endsExpression(k) || k == ALangLexer.OR || k == ALangLexer.LBRACE)) {
                return last;
            }
            last = t;
        }
        return last;
    }

    /** Tokens that an expression never contains at its own depth: what comes before or after one. */
    private static boolean endsExpression(int k) {
        return switch (k) {
            case ALangLexer.IF, ALangLexer.WHILE, ALangLexer.RETURN, ALangLexer.ASSIGN, ALangLexer.PLUS_ASSIGN,
                 ALangLexer.MINUS_ASSIGN, ALangLexer.STAR_ASSIGN, ALangLexer.SLASH_ASSIGN, ALangLexer.PERCENT_ASSIGN,
                 ALangLexer.COMMA, ALangLexer.SEMI, ALangLexer.LBRACE, ALangLexer.RBRACE, ALangLexer.ASSERT,
                 ALangLexer.FAT_ARROW, ALangLexer.THEN, ALangLexer.ELSE, ALangLexer.REQUIRES, ALangLexer.ENSURES,
                 ALangLexer.LIMIT, ALangLexer.COLON, ALangLexer.IN, ALangLexer.STEP, ALangLexer.DOTDOT,
                 ALangLexer.DOTDOTEQ -> true;
            default -> false;
        };
    }

    /** Whether {@code t} is the `elif` (or `elsif`, `elseif`) of another language, right after the `}` of an if. */
    private static boolean elseIf(TokenStream ts, Token t) {
        if (t == null || t.getType() != ALangLexer.IDENT) return false;
        String w = t.getText();
        Token before = previous(ts, t);
        return (w.equals("elif") || w.equals("elsif") || w.equals("elseif")) && before != null
            && before.getType() == ALangLexer.RBRACE;
    }

    /** An empty span just before a token: where an edit inserts text in front of it. */
    private Span before(Token t) {
        return new Span(t.getLine(), t.getCharPositionInLine() + 1, 0, file);
    }

    /** The span of a token, in columns. */
    private Span span(Token t) {
        return new Span(t.getLine(), t.getCharPositionInLine() + 1, Source.columns(t.getText()), file);
    }

    /** An empty span just after a token: where an edit inserts text after it. */
    private Span after(Token t) {
        return new Span(t.getLine(), t.getCharPositionInLine() + 1 + Source.columns(t.getText()), 0, file);
    }

    /**
     * The span of {@code tok} with the blanks around it on its line: from the end of {@code before} if that is on the
     * same line, to the start of {@code after} if that is (a null side keeps the token's own edge).
     */
    private Span between(Token before, Token tok, Token after) {
        int start = tok.getCharPositionInLine() + 1;
        if (before != null && before.getLine() == tok.getLine()) start = before.getCharPositionInLine() + 1 + Source.columns(before.getText());
        int end = tok.getCharPositionInLine() + 1 + Source.columns(tok.getText());
        if (after != null && after.getLine() == tok.getLine()) end = after.getCharPositionInLine() + 1;
        return new Span(tok.getLine(), start, end - start, file);
    }

    /** {@code word}, with a space on each side where the token it replaces touches its neighbour: a&&b is a and b. */
    private static String spaced(Token prev, Token tok, Token next, String word) {
        return (prev != null && touches(prev, tok) ? " " : "") + word + (next != null && touches(tok, next) ? " " : "");
    }

    private static boolean touches(Token a, Token b) {
        return a.getStopIndex() + 1 == b.getStartIndex();
    }

    private static boolean wordLike(int t) {
        return isNameLike(t) || t == ALangLexer.INT_LIT || t == ALangLexer.FLOAT_LIT || t == ALangLexer.RPAREN
            || t == ALangLexer.RBRACK;
    }

    /** Whether a token of this type can end a place: x, p.x, xs[i]. */
    private static boolean endsPlace(int t) {
        return isNameLike(t) || t == ALangLexer.RBRACK;
    }

    private static Token next(TokenStream ts, Token tok) {
        for (int i = tok.getTokenIndex() + 1; i < ts.size(); i++) {
            Token t = ts.get(i);
            if (t.getType() == Token.EOF) return null;
            if (t.getChannel() == Token.DEFAULT_CHANNEL) return t;
        }
        return null;
    }

    /** The `}` that closes the brace {@code open}, or null. */
    private static Token closer(TokenStream ts, Token open) {
        int depth = 0;
        for (int i = open.getTokenIndex(); i < ts.size(); i++) {
            Token t = ts.get(i);
            if (t.getType() == Token.EOF) return null;
            if (t.getChannel() != Token.DEFAULT_CHANNEL) continue;
            if (t.getType() == ALangLexer.LBRACE) depth++;
            if (t.getType() == ALangLexer.RBRACE && --depth == 0) return t;
        }
        return null;
    }

    /**
     * What a `let` expects, said plainly: a pattern could start or go on at its name, so the parser also expects the
     * tokens of one, which would turn "expected ':'" into a list of operators and literals.
     */
    private static IntervalSet letExpected(TokenStream ts, Token tok, Token prev, IntervalSet expected) {
        if (prev == null || expected == null) return expected;
        // After the value of a let, `else` may start the block of `let P: T = e else { };`, but `;` is what is missing.
        if (expected.contains(ALangLexer.ELSE) && expected.contains(ALangLexer.SEMI)) {
            IntervalSet without = new IntervalSet(expected);
            without.remove(ALangLexer.ELSE);
            expected = without;
        }
        if (prev.getType() == ALangLexer.LET || prev.getType() == ALangLexer.VAR) {
            return IntervalSet.of(ALangLexer.IDENT).or(IntervalSet.of(ALangLexer.LPAREN));
        }
        if (tok.getType() == ALangLexer.ASSIGN) {
            // `let x = ...` or `let (a, b) = ...`: the `=` of a let before its type.
            int depth = 0;
            for (int i = prev.getTokenIndex(); i >= 0; i--) {
                Token t = ts.get(i);
                if (t.getChannel() != Token.DEFAULT_CHANNEL) continue;
                int k = t.getType();
                if (k == ALangLexer.RPAREN || k == ALangLexer.RBRACK) depth++;
                else if ((k == ALangLexer.LPAREN || k == ALangLexer.LBRACK) && --depth < 0) return expected;
                else if (depth == 0 && (k == ALangLexer.LET || k == ALangLexer.VAR)) return IntervalSet.of(ALangLexer.COLON);
                else if (depth == 0 && (k == ALangLexer.SEMI || k == ALangLexer.LBRACE || k == ALangLexer.RBRACE
                    || k == ALangLexer.COLON)) {
                    return expected;
                }
            }
        }
        return expected;
    }

    /**
     * A character the lexer does not know, as a message shows it: in backticks, or by its code point when
     * it would not show there. A byte order mark, a no-break space or a form feed printed as itself made
     * "unexpected character ``", which names nothing the reader can find.
     */
    private static String strayCharacter(String s) {
        return invisible(s) ? String.format(Locale.ROOT, "U+%04X", s.codePointAt(0)) : "`" + s + "`";
    }

    /** Control characters, format characters such as U+FEFF and U+200B, and spaces other than ' '. */
    private static boolean invisible(String s) {
        return switch (Character.getType(s.codePointAt(0))) {
            case Character.CONTROL, Character.FORMAT, Character.SPACE_SEPARATOR, Character.LINE_SEPARATOR,
                 Character.PARAGRAPH_SEPARATOR -> true;
            default -> false;
        };
    }

    /** Whether the `{` at tok ends the head of a `while let` that has no `limit`. */
    private static boolean whileLetWithoutLimit(TokenStream ts, Token tok) {
        for (int i = tok.getTokenIndex() - 1; i >= 1; i--) {
            int t = ts.get(i).getType();
            if (t == ALangLexer.LIMIT || t == ALangLexer.SEMI || t == ALangLexer.LBRACE || t == ALangLexer.RBRACE) return false;
            if (t == ALangLexer.LET) return ts.get(i - 1).getType() == ALangLexer.WHILE;
        }
        return false;
    }

    /**
     * Whether {@code tok}, a `{`, opens the body of a `while` with a condition and no `limit`: back over balanced
     * brackets to the `while`, so that a condition ending in a call, an index or parentheses counts too
     * (`while i < len(xs) {`), where the parser reports the error inside those brackets.
     */
    private static boolean whileWithoutLimit(TokenStream ts, Token tok) {
        int depth = 0;
        for (int i = tok.getTokenIndex() - 1; i >= 0; i--) {
            Token tk = ts.get(i);
            if (tk.getChannel() != Token.DEFAULT_CHANNEL) continue;
            int t = tk.getType();
            if (t == ALangLexer.RPAREN || t == ALangLexer.RBRACK) {
                depth++;
            } else if (t == ALangLexer.LPAREN || t == ALangLexer.LBRACK) {
                if (depth-- == 0) return false;
            } else if (t == ALangLexer.SEMI || t == ALangLexer.LBRACE || t == ALangLexer.RBRACE
                || (t == ALangLexer.LIMIT && depth == 0)) {
                return false;
            } else if (t == ALangLexer.WHILE) {
                // `while {` has no condition either: missingFeature says so.
                return depth == 0 && i < tok.getTokenIndex() - 1;
            }
        }
        return false;
    }

    /**
     * Whether {@code tok}, a `{` after a capitalized name, opens a struct value: `Name { field: ...`, or with
     * {@code empty} `Name {}` too.
     */
    private static boolean structBraces(TokenStream ts, Token tok, boolean empty) {
        Token first = next(ts, tok);
        if (first == null) return false;
        if (first.getType() == ALangLexer.RBRACE) return empty;
        Token second = next(ts, first);
        return first.getType() == ALangLexer.IDENT && second != null && second.getType() == ALangLexer.COLON;
    }

    private static boolean slicedBefore(TokenStream ts, Token close) {
        int depth = 0;
        for (int i = close.getTokenIndex() - 1; i >= 0; i--) {
            int t = ts.get(i).getType();
            if (t == ALangLexer.RBRACK || t == ALangLexer.RPAREN) depth++;
            else if (t == ALangLexer.LBRACK || t == ALangLexer.LPAREN) {
                if (depth == 0) return false;
                depth--;
            } else if (t == ALangLexer.DOTDOT && depth == 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * The first escape that is not one in the string or character literal that the quote {@code tok} opens, up to
     * its closing quote or the end of the line, or null when every escape there is valid.
     */
    private static String badEscape(Token tok, char quote) {
        CharStream cs = tok.getInputStream();
        if (cs == null) return null;
        int end = cs.size();
        for (int i = tok.getStartIndex() + 1; i < end; i++) {
            int c = cs.getText(Interval.of(i, i)).charAt(0);
            if (c == quote || c == '\n' || c == '\r') return null;
            if (c != '\\') continue;
            if (i + 1 >= end) return "\\";
            char e = cs.getText(Interval.of(i + 1, i + 1)).charAt(0);
            if ("ntr0\\\"'".indexOf(e) >= 0) {
                i++;
                continue;
            }
            if (e == 'x') {
                String hex = cs.getText(Interval.of(i + 2, Math.min(i + 3, end - 1)));
                if (hex.length() == 2 && hex.chars().allMatch(h -> Character.digit(h, 16) >= 0)) {
                    i += 3;
                    continue;
                }
                return "\\x" + (hex.isEmpty() || Character.digit(hex.charAt(0), 16) < 0 ? "" : hex.substring(0, 1));
            }
            if (e == 'u') {
                int j = i + 2;
                boolean open = j < end && cs.getText(Interval.of(j, j)).charAt(0) == '{';
                int digits = 0;
                for (j = j + 1; open && j < end && Character.digit(cs.getText(Interval.of(j, j)).charAt(0), 16) >= 0; j++) digits++;
                if (open && digits > 0 && j < end && cs.getText(Interval.of(j, j)).charAt(0) == '}') {
                    i = j;
                    continue;
                }
                return "\\u";
            }
            return e == '\n' || e == '\r' ? "\\" : "\\" + e;
        }
        return null;
    }

    /**
     * `for mut x in xs`: `mut` goes before the collection, in the program's own names when the loop is written
     * `for mut NAME in NAME`.
     */
    private static String forMut(TokenStream ts, Token mut) {
        Token name = next(ts, mut);
        Token in = name == null ? null : next(ts, name);
        Token xs = in == null ? null : next(ts, in);
        boolean own = name != null && name.getType() == ALangLexer.IDENT && in != null && in.getType() == ALangLexer.IN
            && xs != null && xs.getType() == ALangLexer.IDENT;
        String x = own ? name.getText() : "x";
        String c = own ? xs.getText() : "xs";
        return "`mut` goes before the collection: `for " + x + " in mut " + c + " { }` makes " + x
            + " each element itself, so that changing " + x + " changes " + c;
    }

    /**
     * The first `-` of `x--;` when the error is at its `;`: two `-` that touch, after the end of a place (x, p.x,
     * xs[i]), as `x++;` has its `++`. Null otherwise.
     */
    private static Token decrement(TokenStream ts, Token tok) {
        if (tok.getType() != ALangLexer.SEMI) return null;
        Token second = previous(ts, tok);
        if (second == null || second.getType() != ALangLexer.MINUS) return null;
        Token first = previous(ts, second);
        if (first == null || first.getType() != ALangLexer.MINUS || !touches(first, second)) return null;
        Token place = previous(ts, first);
        return place != null && endsPlace(place.getType()) ? first : null;
    }

    private static Token previous(TokenStream ts, Token tok) {
        for (int i = tok.getTokenIndex() - 1; i >= 0; i--) {
            Token t = ts.get(i);
            if (t.getChannel() == Token.DEFAULT_CHANNEL) return t;
        }
        return null;
    }

    private static String describe(IntervalSet expected) {
        if (expected == null || expected.isNil()) return null;
        if (expected.size() == 1 && expected.contains(ALangParser.STRING_LIT)) return "a string in quotes";
        List<String> names = new ArrayList<>();
        boolean expr = false;
        boolean operator = false;
        boolean type = false;
        for (int t : expected.toList()) {
            if (t == ALangParser.INT_LIT || t == ALangParser.FLOAT_LIT || t == ALangParser.STRING_LIT
                || t == ALangParser.CHAR_LIT) {
                expr = true;
                continue;
            }
            // The `?` after an Option or Result is one of the operators that may follow a value.
            // So are the `[` of an index and the `(` of a call of a function value.
            if (isBinaryOperator(t) || t == ALangParser.DOT || t == ALangParser.QUESTION
                || t == ALangParser.LBRACK && expected.contains(ALangParser.PLUS)
                || t == ALangParser.LPAREN && (expected.contains(ALangParser.PLUS) || expected.contains(ALangParser.DOT))) {
                operator = true;
                continue;
            }
            if (t >= ALangParser.BOOL && t <= ALangParser.LIST) {
                type = true;
                continue;
            }
            if (t == ALangParser.IDENT) {
                names.add("a name");
                continue;
            }
            if (Contextual.is(t)) {
                // `type` starts a declaration too, where no name is expected.
                if (expected.contains(ALangParser.IDENT)) continue;
            }
            String lit = ALangParser.VOCABULARY.getLiteralName(t);
            if (lit != null) names.add(lit);
            else if (t == Token.EOF) names.add("end of file");
        }
        if (type && !expr) names.add(0, "a type");
        if (expr) names.add(0, "an expression");
        if (operator) names.add("an operator");
        if (names.isEmpty()) return null;
        // The declarations a file may have next (end of file, import, fn, tool, host, const, struct, type, enum, interface,
        // impl, test, priv) are listed; a longer list is where a statement or expression could go.
        if (names.size() > (names.contains("end of file") ? 13 : 8)) return "a statement or expression";
        if (names.size() == 1) return names.get(0);
        if (names.size() == 2) return names.get(0) + " or " + names.get(1);
        return "one of " + String.join(", ", names);
    }

    private static final String FOR_LOOPS = "for loops iterate a range or a collection: for i in 0..n { ... } or for x in xs { ... }";

    /**
     * The `(` after `for` when {@code tok} is inside the parentheses it opens and no `in` came before it: a loop written
     * as in C. Null otherwise, also for `for (a, b) in xs`, a pattern.
     */
    private static Token cStyleFor(TokenStream ts, Token tok) {
        int depth = 0;
        for (int i = tok.getTokenIndex() - 1; i >= 0; i--) {
            Token t = ts.get(i);
            if (t.getChannel() != Token.DEFAULT_CHANNEL) continue;
            int k = t.getType();
            if (k == ALangLexer.RPAREN || k == ALangLexer.RBRACK) {
                depth++;
            } else if (k == ALangLexer.LPAREN || k == ALangLexer.LBRACK) {
                if (depth-- > 0) continue;
                Token before = previous(ts, t);
                return k == ALangLexer.LPAREN && before != null && before.getType() == ALangLexer.FOR ? t : null;
            } else if (k == ALangLexer.SEMI || k == ALangLexer.LBRACE || k == ALangLexer.RBRACE || k == ALangLexer.IN) {
                return null;
            }
        }
        return null;
    }

    /**
     * The hint for an operator of another language that lexes as two of ALang's, `**` as `*` `*`: the second where an
     * operand must start, right after the first. Null for anything else.
     */
    private static String foreignOperator(Token tok, Token prev, IntervalSet expected) {
        if (prev == null || expected == null) return null;
        int t = tok.getType();
        int p = prev.getType();
        // `x as i32`: right after an operand, where `;` or an operator could come.
        if (t == ALangLexer.AS && endsOperand(p) && (expectsOperator(expected) || expected.contains(ALangLexer.SEMI))) {
            return "there is no `as`; convert with the type's name, called as a function: i32(x), f64(n), u8(c); "
                + "it traps if the value does not fit";
        }
        if (!touches(prev, tok) || !expected.contains(ALangLexer.INT_LIT)) return null;
        if (p == ALangLexer.STAR && t == ALangLexer.STAR) return "there is no `**` operator; raise to a power with pow(x, n)";
        if (p == ALangLexer.EQ && t == ALangLexer.ASSIGN) return "there is no `===`; `==` compares two values of the same type";
        if (p == ALangLexer.NEQ && t == ALangLexer.ASSIGN) return "there is no `!==`; write `!=`";
        if (p == ALangLexer.LT && t == ALangLexer.GT) return "`<>` is written `!=`";
        if (p == ALangLexer.LE && t == ALangLexer.GT) return "there is no `<=>`; compare(a, b) is -1, 0 or 1";
        if (p == ALangLexer.SHR && t == ALangLexer.GT) {
            return "there is no `>>>`; `>>` shifts zeros in on an unsigned type (u8 to u128) and copies the sign bit on a signed one";
        }
        return null;
    }

    /** Whether the operator at {@code tok}, after {@code prev}, is one {@link #foreignOperator} replaces with `==` or `!=`. */
    private static boolean equalityOperator(Token tok, Token prev, IntervalSet expected) {
        if (prev == null || expected == null || !touches(prev, tok) || !expected.contains(ALangLexer.INT_LIT)) return false;
        int t = tok.getType();
        int p = prev.getType();
        return (p == ALangLexer.EQ || p == ALangLexer.NEQ) && t == ALangLexer.ASSIGN || p == ALangLexer.LT && t == ALangLexer.GT;
    }

    /**
     * Whether a word between {@code prev} and {@code next} stands where a name is declared or read: after `let`, `fn`,
     * `struct`, ... or a `.`, or before the `:` of a type or the `=` of a value.
     */
    private static boolean nameSlot(int prev, Token next) {
        return switch (prev) {
            case ALangLexer.LET, ALangLexer.VAR, ALangLexer.CONST, ALangLexer.FN, ALangLexer.STRUCT, ALangLexer.ENUM,
                 ALangLexer.TYPE, ALangLexer.INTERFACE, ALangLexer.FOR, ALangLexer.DOT -> true;
            default -> next != null && (next.getType() == ALangLexer.COLON || next.getType() == ALangLexer.ASSIGN);
        };
    }

    /** Whether {@code tok} is the suffix of the number literal {@code prev} in another language: 1u8, 10L, 1.0f. */
    private static boolean literalSuffix(Token tok, Token prev) {
        return prev != null && (prev.getType() == ALangLexer.INT_LIT || prev.getType() == ALangLexer.FLOAT_LIT)
            && touches(prev, tok) && tok.getText().matches("[iu](8|16|32|64|128|size)|f32|f64|[uUlLfFdD]{1,3}");
    }

    private static final String LET_MUT = "a variable that changes is declared with `var`: var x: i64 = 0; a `let` never changes";

    private static final String TERNARY = "there is no `c ? a : b`; write `if c then a else b`. A `?` after an Option or "
        + "Result, as in `parse_i64(s)?`, takes its value out, or returns its Option.None or Result.Err";

    /** Whether a token type is a primitive type's name, as in `i64::MAX`. */
    private static boolean primitive(int t) {
        return switch (t) {
            case ALangLexer.I8, ALangLexer.I16, ALangLexer.I32, ALangLexer.I64, ALangLexer.I128, ALangLexer.U8, ALangLexer.U16,
                 ALangLexer.U32, ALangLexer.U64, ALangLexer.U128, ALangLexer.F32, ALangLexer.F64 -> true;
            default -> false;
        };
    }

    private static final String WHILE_LIMIT = "while loops must state an iteration limit: while cond limit 1000 { ... }";

    private static String structValues(String name) {
        return "struct values are built with named arguments: " + name + "(field: value, ...)";
    }

    private static String hint(TokenStream ts, Token tok, Token prev, Token prev2, IntervalSet expected) {
        int t = tok.getType();
        int p = prev == null ? -1 : prev.getType();
        String foreign = switch (t) {
            case ALangLexer.AMPAMP -> "use the keyword `and` instead of `&&`";
            case ALangLexer.PIPEPIPE -> "use the keyword `or` instead of `||`";
            case ALangLexer.BANG -> "use the keyword `not` for negation (`!=` is still the inequality operator)";
            case ALangLexer.COLONCOLON -> primitive(p)
                ? "the constants of a number type are written with a dot: i64.MAX, u8.MIN, f64.PI, f64.INFINITY"
                : "enum variants are accessed with a dot: Color.Red, Shape.Circle(1.0)";
            case ALangLexer.PLUSPLUS -> "there is no ++ operator; write `x += 1;`";
            case ALangLexer.QUESTION -> TERNARY;
            case ALangLexer.IDENT -> switch (tok.getText()) {
                case "elif", "elsif", "elseif" -> "use `else if`";
                case "loop" -> LOOP;
                case "def", "func", "function" -> "functions are declared with `fn name(x: i32) -> i32 { ... }`";
                default -> null;
            };
            default -> null;
        };
        if (foreign != null) return foreign;
        String operator = foreignOperator(tok, prev, expected);
        if (operator != null) return operator;
        if (t == ALangLexer.MUT && p == ALangLexer.LET) return LET_MUT;
        if (literalSuffix(tok, prev)) {
            return "a number literal has no suffix: it takes the type it is used as (let x: u8 = 1;), or is converted "
                + "to one, u8(1), f32(1.5)";
        }
        // `c ? a : b` reads `c?` as the `?` of an Option or Result, and stops at `a`.
        if (p == ALangLexer.QUESTION) return TERNARY;
        if (elseIf(ts, prev)) return "use `else if`";
        // `loop { }` reads `loop` as a name, so the error is at the `{` after it.
        if (t == ALangLexer.LBRACE && p == ALangLexer.IDENT && prev.getText().equals("loop")) return LOOP;
        if (t == ALangLexer.ERROR_CHAR) {
            String s = tok.getText();
            if (s.equals("#")) return "comments start with //";
            if (s.equals("`")) return "a template string is an f-string: f\"x = {x}\"";
            if (s.equals("\"") || s.equals("'")) {
                String escape = badEscape(tok, s.charAt(0));
                if (escape != null) {
                    if (escape.equals("\\u")) {
                        return "a \\u escape gives a character by its code point in hex, in braces: \\u{e9}, \\u{1F600}";
                    }
                    return "`" + escape + "` is not an escape; the escapes are \\n \\t \\r \\0 \\\\ \\\" \\' \\xHH (two hex digits) and "
                        + "\\u{HHHH} (a code point); r\"...\" reads backslashes as they are";
                }
            }
            if (s.equals("\"")) {
                return "unterminated string literal; a \"...\" string closes on the same line (use \\n for newlines, or \"\"\" for text of several lines)";
            }
            if (s.equals("'")) return "strings use double quotes \"...\"; single quotes are for one-byte character literals like 'a'";
            if (s.equals("﻿") && tok.getStartIndex() == 0) {
                return "the file starts with a byte order mark (U+FEFF); save it as UTF-8 without a BOM";
            }
            if (invisible(s)) {
                return strayCharacter(s) + " is an invisible character that is not part of ALang syntax; "
                    + "delete it, or replace it with a plain space";
            }
            return "the character '" + s + "' is not part of ALang syntax";
        }
        if (t == ALangLexer.STAR && p == ALangLexer.SLASH) return "a block comment that is never closed; end it with */";
        if (p == ALangLexer.RBRACE && expected != null && expected.size() == 1 && expected.contains(ALangParser.ELSE)) {
            return "a loop that gives a value ends with `else` and the value it has when no break leaves it: "
                + "let i: i64 = for i, x in xs { if x == 0 { break i; } } else -1;";
        }
        if (t == ALangLexer.LBRACE && whileLetWithoutLimit(ts, tok)) {
            return "while loops must state an iteration limit: while let Option.Some(x) = next(xs) limit 1000 { ... }";
        }
        boolean named = t == ALangLexer.LBRACE && p == ALangLexer.IDENT && Character.isUpperCase(prev.getText().charAt(0));
        // `Name { field:` before the limit: `while p != Point { x: 0 } limit 9 {` opens no body at its first `{`.
        // `Name {}` after it: `while s == State.Done {}` is a loop with an empty body.
        if (named && structBraces(ts, tok, false)) return structValues(prev.getText());
        if (t == ALangLexer.LBRACE && whileWithoutLimit(ts, tok)) return WHILE_LIMIT;
        if (named && structBraces(ts, tok, true)) return structValues(prev.getText());
        // `|a, b| a < b` where an argument or value starts.
        if (t == ALangLexer.PIPE && switch (p) {
            case ALangLexer.LPAREN, ALangLexer.COMMA, ALangLexer.ASSIGN, ALangLexer.RETURN -> true;
            default -> false;
        }) {
            return "a closure is written as a function without a name, with every type: "
                + "sort_by(mut xs, fn(a: i64, b: i64) -> bool => a < b)";
        }
        // `fn(x) => x > 0`: a closure's parameter without its type.
        if ((t == ALangLexer.RPAREN || t == ALangLexer.COMMA) && p == ALangLexer.IDENT) {
            Token open = opener(ts, tok);
            if (open != null && open.getType() == ALangLexer.LPAREN && open.getTokenIndex() > 0
                && ts.get(open.getTokenIndex() - 1).getType() == ALangLexer.FN) {
                return "each parameter of a closure has its type, and so does its result: fn(" + prev.getText()
                    + ": i64) -> bool => " + prev.getText() + " > 0";
            }
        }
        String missing = missingFeature(ts, tok, prev, prev2, expected);
        if (missing != null) return missing;
        if (t == ALangLexer.LPAREN && p == ALangLexer.IDENT && prev2 != null && prev2.getType() == ALangLexer.DOT) {
            return "there are no methods; call functions with the value as an argument, e.g. len(xs) instead of xs.len()";
        }
        // `limit` is also a name, so it is expected where an expression starts too: not a `while` there.
        if (expected != null && expected.contains(ALangLexer.LIMIT) && t == ALangLexer.LBRACE
            && !expected.contains(ALangLexer.INT_LIT)) {
            return WHILE_LIMIT;
        }
        if (t == ALangLexer.LBRACE && p == ALangLexer.IDENT && Character.isUpperCase(prev.getText().charAt(0))) {
            return structValues(prev.getText());
        }
        if (t == ALangLexer.ASSIGN && p == ALangLexer.RBRACK && slicedBefore(ts, prev)) {
            return "a slice is a value, not a place; set the elements one at a time: for i in a..b { xs[i] = v; }";
        }
        if (p == ALangLexer.FOR && t == ALangLexer.LPAREN) return FOR_LOOPS;
        if (p == ALangLexer.FOR && t == ALangLexer.MUT) return forMut(ts, tok);
        if (expected != null && expected.contains(ALangLexer.COLON)
            && (t == ALangLexer.COMMA || t == ALangLexer.RPAREN) && p == ALangLexer.IDENT) {
            return "parameters need explicit types: fn f(x: i32, ys: mut list[i32; 8])";
        }
        // Only where an operator could follow, or right after an expression that has one: elsewhere (`fn id<T>`,
        // `1 | 2 =>`) it is not about precedence. A shift does not chain (`x << 2 + 1`) and an assert's expression is
        // followed only by `,` or `;` (`assert x & 1 == 1;`), so there the operator before is what tells. Right after
        // another operator (`a * *b`, `Option<>`) it is an operand that is missing, which no parentheses give.
        if (isBinaryOperator(t) && prev != null && !isBinaryOperator(p) && (expectsOperator(expected) || operatorBefore(ts, tok))) {
            if (t == ALangLexer.AND || t == ALangLexer.OR) return "`and` and `or` cannot be mixed without parentheses: (a and b) or c";
            if (t == ALangLexer.EQ || t == ALangLexer.NEQ || t == ALangLexer.LT || t == ALangLexer.LE
                || t == ALangLexer.GT || t == ALangLexer.GE) {
                return "comparisons do not chain and bitwise expressions must be parenthesized before comparing: "
                    + "write a < b and b < c, or (flags & MASK) == 0";
            }
            return "bitwise operators (& | ^ << >>) cannot be combined with other operators without parentheses: "
                + "(a & b) | c, (x << 2) + 1";
        }
        // `x in xs`: an operator of Python's and JavaScript's.
        if (t == ALangLexer.IN && endsOperand(p) && !inForHeader(ts, tok)) {
            return "there is no `in` operator; contains(xs, x) tells whether a list, set, str or map (its keys) has x";
        }
        if (isKeyword(t) && expected != null && expected.contains(ALangLexer.IDENT) && nameSlot(p, next(ts, tok))) {
            return "`" + tok.getText() + "` is a reserved word; choose another name";
        }
        if (expected != null && expected.contains(ALangLexer.SEMI) && expected.size() <= 3) {
            return "add `;` at the end of the previous statement";
        }
        return null;
    }

    private static final String NO_STR_CONVERSION = "there is no str() conversion; build text with append(mut s, value) "
        + "into a str[N] variable, and change the capacity of a str with str[N](s)";

    private static final String LOOP = "there is no `loop`; use `while true limit N { ... break; }` or `for i in 0..n { ... }`";

    private static final String FORMAT_STRINGS = "a format string is f\"x = {x}\", with a lowercase f; there are no other "
        + "string prefixes but r for raw text, r\"C:\\dir\"";

    private static final String FSTRING = "each {...} of an f-string holds one expression with no quotes, braces or line breaks "
        + "in it (store such a part first: let part: str[16] = ...; then f\"... {part}\"), and a brace of the text is "
        + "written {{ or }}: f\"{{\\\"n\\\": {n}}}\"";

    private static final String TUPLES ="a tuple is built as (a, b), read as t.0 and t.1, and taken apart with a typed "
        + "let: let (a, b): (i64, i64) = pair;";

    /** Constructs common in other languages that ALang leaves out, each with the ALang way to write it. */
    private static String missingFeature(TokenStream ts, Token tok, Token prev, Token prev2, IntervalSet expected) {
        if (expected == null) return null;
        int t = tok.getType();
        int p = prev == null ? -1 : prev.getType();
        String word = tok.getText();
        if ((p == ALangLexer.STR && t == ALangLexer.LPAREN) || (t == ALangLexer.STR && expected.contains(ALangLexer.INT_LIT))) {
            // `str(x)`: a value turned into text, or a str whose capacity is left out.
            return NO_STR_CONVERSION;
        }
        String capacity = missingCapacity(ts, tok, p, expected);
        if (capacity != null) return capacity;
        if (p == ALangLexer.WHILE && t == ALangLexer.LBRACE) {
            return "a while loop needs a condition and a limit: while i < n limit 1000 { ... }";
        }
        if ((t == ALangLexer.LBRACK || t == ALangLexer.LT) && p == ALangLexer.IDENT && !expectsOperator(expected)
            && isCollection(prev.getText())) {
            return Hints.COLLECTIONS; // map[K, V], HashMap<K, V>, set[T]
        }
        if (t == ALangLexer.LBRACE && expected.contains(ALangLexer.INT_LIT) && switch (p) {
            case ALangLexer.ASSIGN, ALangLexer.RETURN, ALangLexer.LPAREN, ALangLexer.COMMA, ALangLexer.COLON -> true;
            default -> false;
        }) {
            // `{` where a value must start: `= {}`, `return {...}`, `f({...})`.
            return "`{ }` is a block, not a value: an empty list is [], a struct value is Name(field: value, ...), "
                + "and there are no map or set literals";
        }
        if (t == ALangLexer.STRING_LIT && p == ALangLexer.IDENT && prev.getStopIndex() + 1 == tok.getStartIndex()
            && switch (prev.getText()) {
                case "f", "F", "r", "b", "s" -> true;
                default -> false;
            }) {
            return prev.getText().equals("f") ? FSTRING : FORMAT_STRINGS; // f"{"x"}", F"{x}", b"...", s"..."
        }
        if (t == ALangLexer.CONST && expected.contains(ALangLexer.LET)) {
            return "a const is declared at the top level of the file; inside a function, use let NAME: T = value;";
        }
        if (t == ALangLexer.IF && endsOperand(p) && prev.getLine() == tok.getLine() && elseOnLine(ts, tok)) {
            return "there is no `a if c else b`; write if c then a else b: let x: i64 = if c then 1 else 2;";
        }
        if (expected.contains(ALangLexer.STRUCT)) {
            // Where a top-level declaration may start.
            if (t == ALangLexer.LET || t == ALangLexer.VAR || t == ALangLexer.IDENT && word.equals("static")) {
                return "there are no global variables; use `const NAME: T = value;` for a fixed value, "
                    + "and pass changing state to functions as a `mut` parameter";
            }
            if (t == ALangLexer.IDENT && switch (word) {
                case "pub", "export", "public", "private" -> true;
                default -> false;
            }) {
                return word.equals("private")
                    ? "write `priv`: priv fn helper() { } is for this file only, and the files that import it cannot use it"
                    : "there is no `" + word + "`: every top-level declaration not marked `priv` can be used by the files "
                        + "that import this one; remove it";
            }
            if (t == ALangLexer.IDENT && (word.equals("class") || word.equals("trait") || word.equals("protocol"))) {
                return word.equals("class")
                    ? "there are no classes or methods; declare the data with `struct Name { field: T, }` and the "
                        + "behavior with functions that take it as a parameter: fn area(s: Shape) -> f64"
                    : "write `interface Name { fn f(x: Self) -> i64; }` and bind a function per type: impl Name for Point { f = point_f; }";
            }
            if (t == ALangLexer.IMPORT) return "imports come first: move this import above every other declaration of the file";
            if (t == ALangLexer.IDENT && switch (word) {
                case "use", "include", "require", "from", "package", "module", "mod" -> true;
                default -> false;
            }) {
                return "to use the declarations of another file, import it at the top of this one: import \"helpers.al\"; "
                    + "(a path relative to this file). There are no modules or namespaces";
            }
        }
        if (p == ALangLexer.IMPORT && t != ALangLexer.STRING_LIT && !expectsOperator(expected)) {
            // `import math;`, `import foo.bar;`, `import { x } from ...`
            return "import names a file, in quotes, relative to this one: import \"helpers.al\";";
        }
        // `Vec<T>`, or `List[int]` / `Optional[int]` where a type starts (elsewhere `xs[` is an index).
        if ((t == ALangLexer.LT || t == ALangLexer.LBRACK && prev2 != null
                && (prev2.getType() == ALangLexer.COLON || prev2.getType() == ALangLexer.ARROW))
            && p == ALangLexer.IDENT && !expectsOperator(expected)) {
            return "a list, array or map takes its element types in brackets: list[i64; 16], map[str[8], i64; 16]; a struct "
                + "or enum takes its type arguments in angle brackets, Option<i64>, Pair<i64, str[8]>";
        }
        if (t == ALangLexer.LBRACE && p == ALangLexer.FAT_ARROW) {
            // `=>` then `{` where a value must come: an arm of a match expression.
            return "the arms of a match expression are values, not blocks: let x: str[8] = match n { 1 => \"one\", _ => \"many\" }; "
                + "for statements in an arm, use a match statement: match n { 1 => { ... } _ => { ... } }";
        }
        if (t == ALangLexer.LBRACE && expected.contains(ALangLexer.THEN)) {
            return "an if expression is written with `then` and no braces: let x: i64 = if c then 1 else 2;";
        }
        if (t == ALangLexer.IF && expected.contains(ALangLexer.INT_LIT) && !expected.contains(ALangLexer.LET)) {
            // Where an operand must start: an if expression is a whole expression.
            return "an if expression is never an operand; put it in parentheses: 1 + (if c then 2 else 3)";
        }
        // `fn helper(...) { }` inside a body: `fn` starts a closure there, which has no name.
        if (p == ALangLexer.FN && Formatter.nameLike(t) && expected != null && expected.contains(ALangLexer.LPAREN)) {
            return "functions cannot be nested; declare every fn at the top level, or write a closure where it is used, "
                + "which has no name: count_if(xs, fn(x: i64) -> bool => x > 0)";
        }
        if (t == ALangLexer.FN) {
            if (expected.contains(ALangLexer.LET)) {
                return "functions cannot be nested; declare every fn at the top level, or write a closure where it is "
                    + "used: count_if(xs, fn(x: i64) -> bool => x > 0)";
            }
            if (expected.contains(ALangLexer.I64)) {
                return "a function type is written fn(i64) -> i64; a closure has no name, and every type: "
                    + "fn(x: i64) -> i64 => x + 1";
            }
        }
        if (t == ALangLexer.COMMA) {
            // A comma inside parentheses that do not belong to a call, constructor, pattern or declaration.
            Token open = opener(ts, tok);
            if (open != null && open.getType() == ALangLexer.LPAREN) {
                Token before = previous(ts, open);
                if (before == null || !isNameLike(before.getType())) return TUPLES;
            }
        }
        if (t == ALangLexer.DOTDOT) {
            Token open = opener(ts, tok);
            if (open != null && open.getType() == ALangLexer.LBRACK) {
                return "a range is not a value; a slice is xs[a..b], and a list of numbers is built in a loop: "
                    + "for i in a..b { push(mut xs, i); }";
            }
        }
        if (t == ALangLexer.IDENT && (word.equals("by") || word.equals("step_by")) && expected.contains(ALangLexer.LBRACE)
            && inForHeader(ts, tok)) {
            return "a range counts by a step with `step`: for i in 0..10 step 2 { }; to count down, add `rev`: "
                + "for i in rev 0..10 { } goes 9, 8, ..., 0";
        }
        if (t == ALangLexer.ASSIGN && expected.contains(ALangLexer.COMMA) && expected.contains(ALangLexer.RBRACE)) {
            // `=` in an enum's variants.
            Token open = opener(ts, tok);
            Token name = open == null ? null : previous(ts, open);
            Token keyword = name == null ? null : previous(ts, name);
            if (keyword != null && keyword.getType() == ALangLexer.ENUM) {
                return "enum variants have no numeric values; when you need a number, map each variant to it with a match";
            }
        }
        return null;
    }

    /** A str, list or array type without its capacity: {@code str}, {@code list<T>}, {@code list[T]}, {@code [T]}. */
    private static String missingCapacity(TokenStream ts, Token tok, int p, IntervalSet expected) {
        int t = tok.getType();
        if (p == ALangLexer.STR && t != ALangLexer.LBRACK && expected.contains(ALangLexer.LBRACK)) {
            return "a string type needs its capacity in bytes: str[64]";
        }
        if (p == ALangLexer.LIST && t != ALangLexer.LBRACK && expected.contains(ALangLexer.LBRACK)) {
            return "a list type needs an element type and a capacity: list[i64; 16]";
        }
        if (t == ALangLexer.RBRACK && expected.contains(ALangLexer.SEMI)) {
            // A `]` that closes a `[` is unexpected only in a type: in an expression it closes an index
            // or a literal. (A stray `]`, as in `xs[0]];`, closes nothing.)
            Token open = opener(ts, tok);
            if (open != null && open.getType() == ALangLexer.LBRACK) {
                Token kind = previous(ts, open);
                if (kind != null && (kind.getType() == ALangLexer.MAP || kind.getType() == ALangLexer.SET)) {
                    return "maps and sets need a capacity after `;`: map[str[16], i64; 64] holds up to 64 entries, "
                        + "set[i64; 32] up to 32 values";
                }
                return "lists and arrays need a capacity after `;`: list[i64; 16] holds up to 16 items, "
                    + "[i64; 4] exactly 4";
            }
        }
        return null;
    }

    /** Names other languages give maps, dictionaries and sets. */
    private static boolean isCollection(String name) {
        return switch (name) {
            case "map", "Map", "HashMap", "hashmap", "BTreeMap", "TreeMap", "unordered_map", "dict", "Dict",
                 "dictionary", "Dictionary", "OrderedDict", "set", "Set", "HashSet", "BTreeSet", "TreeSet",
                 "unordered_set", "frozenset" -> true;
            default -> false;
        };
    }

    /** The innermost bracket, parenthesis or brace still open at {@code tok}, or null. */
    private static Token opener(TokenStream ts, Token tok) {
        int depth = 0;
        for (int i = tok.getTokenIndex() - 1; i >= 0; i--) {
            Token t = ts.get(i);
            if (t.getChannel() != Token.DEFAULT_CHANNEL) continue;
            switch (t.getType()) {
                case ALangLexer.RPAREN, ALangLexer.RBRACK, ALangLexer.RBRACE -> depth++;
                case ALangLexer.LPAREN, ALangLexer.LBRACK, ALangLexer.LBRACE -> {
                    if (depth == 0) return t;
                    depth--;
                }
                default -> { }
            }
        }
        return null;
    }


    /** Whether {@code tok} is between `for` and the loop's `{`. */
    private static boolean inForHeader(TokenStream ts, Token tok) {
        for (int i = tok.getTokenIndex() - 1; i >= 0; i--) {
            switch (ts.get(i).getType()) {
                case ALangLexer.FOR -> {
                    return true;
                }
                case ALangLexer.LBRACE, ALangLexer.RBRACE, ALangLexer.SEMI -> {
                    return false;
                }
                default -> { }
            }
        }
        return false;
    }

    /** Tokens that can come right before the `(` of a call, constructor, pattern or declaration. */
    /** Whether a token of type {@code t} can end an operand: `3`, `x`, `f(x)`, `xs[i]`. */
    private static boolean endsOperand(int t) {
        return t == ALangLexer.IDENT || t == ALangLexer.INT_LIT || t == ALangLexer.FLOAT_LIT || t == ALangLexer.STRING_LIT
            || t == ALangLexer.CHAR_LIT || t == ALangLexer.TRUE || t == ALangLexer.FALSE || t == ALangLexer.RPAREN
            || t == ALangLexer.RBRACK;
    }

    /** Whether an `else` follows {@code tok} on its line before any `{` or `;`: `a if c else b`, not an if statement. */
    private static boolean elseOnLine(TokenStream ts, Token tok) {
        for (int i = tok.getTokenIndex() + 1; i < ts.size(); i++) {
            Token u = ts.get(i);
            if (u.getChannel() != Token.DEFAULT_CHANNEL) continue;
            if (u.getType() == Token.EOF || u.getLine() != tok.getLine()) return false;
            if (u.getType() == ALangLexer.LBRACE || u.getType() == ALangLexer.SEMI) return false;
            if (u.getType() == ALangLexer.ELSE) return true;
        }
        return false;
    }

    private static boolean isNameLike(int t) {
        return Formatter.nameLike(t) || t >= ALangLexer.BOOL && t <= ALangLexer.LIST;
    }

    private static boolean expectsOperator(IntervalSet expected) {
        if (expected == null) return false;
        for (int t : expected.toList()) if (isBinaryOperator(t)) return true;
        return false;
    }

    /**
     * Whether a binary operator comes before {@code tok} in the expression it ends, outside any brackets: the scan
     * goes back to the start of the statement, an `=`, a `,` or `:` between arguments or fields, or a bracket that
     * opens around it.
     */
    private static boolean operatorBefore(TokenStream ts, Token tok) {
        int depth = 0;
        for (int i = tok.getTokenIndex() - 1; i >= 0; i--) {
            Token tk = ts.get(i);
            if (tk.getChannel() != Token.DEFAULT_CHANNEL) continue;
            int k = tk.getType();
            if (k == ALangLexer.RPAREN || k == ALangLexer.RBRACK) {
                depth++;
            } else if (k == ALangLexer.LPAREN || k == ALangLexer.LBRACK) {
                if (depth-- == 0) return false;
            } else if (k == ALangLexer.SEMI || k == ALangLexer.LBRACE || k == ALangLexer.RBRACE || k == ALangLexer.ASSIGN) {
                return false;
            } else if (depth == 0) {
                if (k == ALangLexer.COMMA || k == ALangLexer.COLON) return false;
                if (isBinaryOperator(k)) return true;
            }
        }
        return false;
    }

    private static boolean isBinaryOperator(int t) {
        return switch (t) {
            case ALangLexer.AND, ALangLexer.OR, ALangLexer.EQ, ALangLexer.NEQ, ALangLexer.LT, ALangLexer.LE,
                 ALangLexer.GT, ALangLexer.GE, ALangLexer.AMP, ALangLexer.PIPE, ALangLexer.CARET,
                 ALangLexer.SHL, ALangLexer.SHR, ALangLexer.PLUS, ALangLexer.MINUS, ALangLexer.STAR,
                 ALangLexer.SLASH, ALangLexer.PERCENT -> true;
            default -> false;
        };
    }

    private static boolean isKeyword(int t) {
        String lit = ALangLexer.VOCABULARY.getLiteralName(t);
        return lit != null && Character.isLetter(lit.charAt(1));
    }
}
