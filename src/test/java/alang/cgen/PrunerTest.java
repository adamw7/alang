package alang.cgen;

import static org.junit.jupiter.api.Assertions.*;

import alang.Harness;
import alang.cli.Frontend;
import java.util.List;
import org.junit.jupiter.api.Test;

/** What {@link Pruner} leaves out of the generated C; CBackendTest builds the C of every program with -Wall -Werror. */
class PrunerTest {
    @Test
    void keepsWhatIsReachedAndNothingElse() {
        String kept = Pruner.prune("""
            #include <stdint.h>
            #define AL_USED(x) al_by_macro(x)
            #define AL_UNUSED 1

            /* ------- tables */

            static const int al_table[2] = {1, 2};
            static const char al_text[] = "}; al_dead(";

            /* ------- empty section */

            /* Not reached: al_table. */
            static int al_dead(void) {
                return al_dead_too();
            }

            /* ------- functions */

            typedef struct {
                int al_x;
            } al_pair;
            typedef char al_pair_is_small[sizeof(al_pair) <= 8 ? 1 : -1];
            typedef struct { int y; } al_other;
            typedef char al_other_is_small[sizeof(al_other) <= 8 ? 1 : -1];
            #ifdef __GNUC__
            static int al_by_macro(int x) { return x; }
            #else
            static int al_by_macro(int x) { return x + al_table[0]; }
            #endif
            /* Why. */
            static int al_f(al_pair p,
                            int c) {
                if (c == '}') return 0; /* al_dead */
                return p.al_x;
            }

            int main(void) {
                al_pair p = {AL_USED(1)};
                return al_f(p, al_text[0]);
            }
            """);
        for (String in : List.of("#include", "AL_USED(x)", "- tables", "al_table[2]", "al_text[]", "- functions", "} al_pair;",
            "al_pair_is_small", "return x;", "al_table[0]", "/* Why. */", "return p.al_x;\n}\n", "int main")) {
            assertTrue(kept.contains(in), () -> in + " is missing from:\n" + kept);
        }
        for (String out : List.of("AL_UNUSED", "empty section", "Not reached", "static int al_dead", "al_other")) {
            assertFalse(kept.contains(out), () -> out + " is left in:\n" + kept);
        }
    }

    @Test
    void aSmallProgramCompilesToASmallFile() {
        Frontend.Result r = Harness.compile(Harness.ROOT.resolve("examples/hello.al"));
        String c = CGen.generate(r.program());
        assertTrue(c.length() < 10_000, () -> "hello.al compiles to " + c.length() + " bytes of C");
        assertFalse(c.contains("al_re_"), "the regular expressions are left in");
    }
}
