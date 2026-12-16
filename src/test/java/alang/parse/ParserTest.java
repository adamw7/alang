package alang.parse;

import static alang.Harness.dynamicTest;
import static org.junit.jupiter.api.Assertions.*;

import alang.Harness;
import alang.parser.*;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;
import org.antlr.v4.runtime.*;
import org.antlr.v4.runtime.atn.PredictionMode;
import org.junit.jupiter.api.*;

/**
 * The quick pass of the parser (QuickParse): where it parses a file, it makes the tree the full LL parse makes; it
 * parses every file without a syntax error, so that the full parse runs only to report one; and it fails on every
 * file with one, which the full parse then reports.
 */
class ParserTest {

    /** The tree of the full parse, as text, or null if it met a syntax error. */
    private static String fullTree(String text) {
        CommonTokenStream tokens = tokens(text);
        ALangParser parser = new ALangParser(tokens);
        parser.removeErrorListeners();
        boolean[] failed = {false};
        parser.addErrorListener(new BaseErrorListener() {
            @Override
            public void syntaxError(Recognizer<?, ?> r, Object symbol, int line, int col, String msg, RecognitionException e) {
                failed[0] = true;
            }
        });
        parser.getInterpreter().setPredictionMode(PredictionMode.LL);
        String tree = parser.program().toStringTree(parser);
        return failed[0] ? null : tree;
    }

    /** The tree of the quick pass, as text, or null if it failed. */
    private static String quickTree(String text) {
        ALangParser.ProgramContext tree = QuickParse.parse(tokens(text));
        return tree == null ? null : tree.toStringTree(Arrays.asList(ALangParser.ruleNames));
    }

    private static CommonTokenStream tokens(String text) {
        ALangLexer lexer = new ALangLexer(CharStreams.fromString(text));
        lexer.removeErrorListeners();
        CommonTokenStream tokens = new CommonTokenStream(lexer);
        tokens.fill();
        return tokens;
    }

    private static List<Path> programs() {
        List<Path> files = new ArrayList<>(Harness.files("examples", ".al"));
        for (String dir : List.of("tests/run", "tests/run/lib", "tests/errors", "tests/stack")) files.addAll(Harness.files(dir, ".al"));
        return files;
    }

    /** Each example and test program: the quick pass parses it exactly when it has no syntax error, to the same tree. */
    @TestFactory
    Stream<DynamicTest> quickPassMakesTheTreeOfTheFullParse() {
        return programs().stream().map(p -> dynamicTest(Harness.name(p), () -> {
            String text = Harness.read(p);
            assertEquals(fullTree(text), quickTree(text));
        }));
    }

    /**
     * The examples with their operators swapped for others, `not` put in, and tokens dropped or doubled: programs the
     * scans of the quick pass decide differently, many with syntax errors. Where the quick pass parses one, the full
     * parse parses it to the same tree. A hundred changed programs per example, each parsed twice: 3.5 s here, and past
     * JUnit's 10 s default on a slow macOS runner, so it gets 30 s.
     */
    @Test
    @Timeout(30)
    void quickPassAgreesWithTheFullParseOnChangedPrograms() {
        List<String> ops = List.of("+", "-", "*", "/", "%", "&", "|", "^", "<<", ">>", "==", "!=", "<", "<=", ">", ">=",
            "and", "or", "not", "(", ")", "[", "]", "if", "then", "else", "match", "?", ".");
        Random rnd = new Random(7);
        int parsed = 0;
        for (Path p : Harness.files("examples", ".al")) {
            List<String> words = new ArrayList<>();
            for (Token t : tokens(Harness.read(p)).getTokens()) {
                if (t.getChannel() == Token.DEFAULT_CHANNEL && t.getType() != Token.EOF) words.add(t.getText());
            }
            for (int k = 0; k < 100; k++) {
                List<String> m = new ArrayList<>(words);
                for (int n = 1 + rnd.nextInt(3); n > 0; n--) {
                    int i = rnd.nextInt(m.size());
                    switch (rnd.nextInt(4)) {
                        case 0 -> {
                            if (ops.contains(m.get(i))) m.set(i, ops.get(rnd.nextInt(18)));
                        }
                        case 1 -> m.add(i, ops.get(rnd.nextInt(ops.size())));
                        case 2 -> m.remove(i);
                        default -> m.add(i, m.get(rnd.nextInt(m.size())));
                    }
                }
                String text = String.join(" ", m);
                String quick = quickTree(text);
                if (quick == null) continue;
                parsed++;
                assertEquals(fullTree(text), quick, text);
            }
        }
        assertTrue(parsed > 100, "the quick pass parsed only " + parsed + " changed programs");
    }

    /** The scans: by the token after the first operand, or the first `and` or `or` at the operand's depth. */
    @Test
    void scansDecideByTheFirstOperator() {
        assertEquals(7, expressionAlt("f(a & b, c)[i].x + 1"));
        assertEquals(3, expressionAlt("-f(a)[i] & 4"));
        assertEquals(4, expressionAlt("flags | 2"));
        assertEquals(5, expressionAlt("a ^ b"));
        assertEquals(6, expressionAlt("~x << 2"));
        assertEquals(1, expressionAlt("if a then b else c"));
        assertEquals(2, expressionAlt("match x { _ => 1 }"));
        assertEquals(1, logicAlt("not f(a or b) == 1 and c"));
        assertEquals(2, logicAlt("a < b or c"));
        assertEquals(3, logicAlt("a + (b and c);"));
        assertEquals(3, logicAlt("x { y and z }"));
    }

    private static int expressionAlt(String text) {
        return QuickParse.expressionAlt(tokens(text));
    }

    private static int logicAlt(String text) {
        return QuickParse.logicAlt(tokens(text));
    }
}
