package alang.check;

import static org.junit.jupiter.api.Assertions.*;

import alang.cli.Frontend;
import alang.diag.*;
import java.util.List;
import org.junit.jupiter.api.Test;

/** What the golden files of tests/errors/W0309 to W0315 leave out: the exact edits, libraries, and the cost of nested loops. */
class LintsTest {

    private static List<Diagnostic> check(String text) {
        Diagnostics d = Frontend.compile(new Source("t.al", text), 0).diags();
        assertFalse(d.hasErrors(), d::renderText);
        return d.all();
    }

    private static List<String> codes(String text) {
        return check(text).stream().map(d -> d.code().name()).toList();
    }

    @Test
    void theFixesReplaceVarAndDeleteTheLabel() {
        List<Diagnostic> ds = check("""
            fn main() {
                var n: i64 = 3;
                rows : for i in 0..n {
                    print(i);
                }
            }
            """);
        assertEquals(List.of(Code.W0309, Code.W0315), ds.stream().map(Diagnostic::code).toList());
        Edit let = ds.get(0).fixes().get(0);
        assertEquals("2:5 3 let", let.span() + " " + let.span().length() + " " + let.replacement());
        Edit label = ds.get(1).fixes().get(0);
        assertEquals("3:5 7 ", label.span() + " " + label.span().length() + " " + label.replacement());
    }

    @Test
    void aLabelOnALineOfItsOwnHasNoFix() {
        List<Diagnostic> ds = check("fn main() {\n    rows:\n    for i in 0..3 {\n        print(i);\n    }\n}\n");
        assertEquals(1, ds.size());
        assertTrue(ds.get(0).fixes().isEmpty());
    }

    @Test
    void aLibraryDeclaresForItsImporters() {
        String decls = "const A: i64 = 1;\npriv const B: i64 = 2;\n";
        assertEquals(List.of("W0311"), codes(decls));
        assertEquals(List.of("W0311", "W0311"), codes(decls + "fn main() {\n    print(1);\n}\n"));
    }

    @Test
    void aTestThatMeansATrapMayLoseAValue() {
        String body = "    var x: u8 = 1;\n    print(x);\n    x = opaque(x) + 255;\n}\nfn opaque(x: u8) -> u8 {\n    return x;\n}\n";
        assertEquals(List.of(), codes("test \"t\" traps R0001 {\n" + body));
    }

    /** A value read only by the next iteration of the outermost loop is found through any nesting, in time linear in it. */
    @Test
    void deepNestsOfLoopsAreQuick() {
        int depth = 24;
        StringBuilder sb = new StringBuilder("fn main() {\n    var x: i64 = 0;\n");
        for (int i = 0; i < depth; i++) sb.append("for k").append(i).append(" in 0..1 {\n");
        sb.append("print(x);\nx = k0;\n");
        sb.append("}\n".repeat(depth)).append("}\n");
        assertEquals(List.of(), codes(sb.toString()));
    }
}
