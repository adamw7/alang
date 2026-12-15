package alang.cli;

import static org.junit.jupiter.api.Assertions.*;

import alang.diag.*;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * The names `alang lsp` goes to, finds and renames: each place a name of the program is written is indexed, at that
 * name, and nothing the checker made is.
 */
class SymbolIndexTest {
    /** Constants as capacities, functions passed by name, or-patterns, a generic enum, a spread, a function in a field. */
    private static final String PROGRAM = """
        const MAX: i64 = 4;
        const LIMIT: i64 = 3;

        struct Point {
            x: i64,
            y: i64 = 0,
        }

        struct Op {
            name: str[8],
            run: fn(i64) -> i64,
        }

        enum Tree<T> {
            Leaf(T),
            Empty,
        }

        enum Shape {
            Circle(i64),
            Rect(i64, i64),
        }

        host fn refund(to: str[8], cents: i64) -> bool limit sum(cents) <= 1000;

        fn is_small(x: i64) -> bool {
            return x < LIMIT;
        }

        fn double(x: i64) -> i64 {
            return x * 2;
        }

        fn apply(xs: list[i64; _], f: fn(i64) -> i64) -> i64 {
            var s: i64 = 0;
            for x in xs {
                s += f(x);
            }
            return s;
        }

        fn width(s: Shape) -> i64 {
            return match s {
                Shape.Circle(w) | Shape.Rect(w, _) => w,
            };
        }

        fn leaf(t: Tree<i64>) -> i64 {
            return match t {
                Tree.Leaf(v) => v,
                Tree.Empty => 0,
            };
        }

        fn moved(p: Point) -> Point {
            return Point(..p, x: p.x + 1);
        }

        fn fake_refund(to: str[8], cents: i64) -> bool {
            return cents < 10;
        }

        fn main() {
            let xs: list[i64; MAX] = [1, 2];
            let label: str[MAX] = "ab";
            let op: Op = Op(name: "dbl", run: double);
            var n: i64 = 0;
            for _ in 0..2 {
                n += 1;
            }
            print(count_if(xs, is_small), apply(xs, double), op.run(n), width(Shape.Rect(2, 3)), leaf(Tree.Leaf(5)));
            print(moved(Point(x: 1)), label, op.name);
        }

        test "refunds" with refund = fake_refund {
            assert refund("a", 5);
        }
        """;

    private static Frontend.Result compile(String text) {
        return Frontend.compile(new Source("names.al", text), 8L << 20);
    }

    /** Renaming any name the program declares, in every place the index has it, leaves a program that checks. */
    @Test
    void renamingAnyNameKeepsTheProgramChecking() {
        Frontend.Result r = compile(PROGRAM);
        assertTrue(r.diags().all().isEmpty(), () -> r.diags().renderText());
        Source main = r.diags().source();
        SymbolIndex index = SymbolIndex.of(r.program());
        Set<Object> symbols = new LinkedHashSet<>();
        for (SymbolIndex.Occurrence o : index.occurrences()) symbols.add(o.symbol());
        int renamed = 0;
        for (Object symbol : symbols) {
            Span decl = index.declaration(symbol);
            String name = SymbolIndex.name(symbol);
            if (decl == null || name.equals("main")) continue;
            List<int[]> ranges = new ArrayList<>();
            for (Span s : index.references(symbol, true)) {
                int[] range = Fixer.range(PROGRAM, s);
                assertEquals(name, PROGRAM.substring(range[0], range[1]), "a reference of `" + name + "` at " + s.line() + ":" + s.col());
                ranges.add(range);
            }
            ranges.sort(Comparator.comparingInt(x -> x[0]));
            StringBuilder sb = new StringBuilder();
            int at = 0;
            for (int[] range : ranges) {
                sb.append(PROGRAM, at, range[0]).append(name).append("_2");
                at = range[1];
            }
            String text = sb.append(PROGRAM.substring(at)).toString();
            Frontend.Result after = compile(text);
            assertTrue(after.diags().all().isEmpty(), () -> "renaming `" + name + "`:\n" + after.diags().renderText());
            renamed++;
        }
        assertTrue(renamed > 30, "renamed " + renamed);
        // `for _`, the closures and the variables the checker makes have no name to rename.
        for (SymbolIndex.Occurrence o : index.occurrences()) {
            assertFalse(SymbolIndex.name(o.symbol()).startsWith("$"), () -> "indexed " + SymbolIndex.name(o.symbol()));
            assertSame(main, o.span().file());
        }
    }

    /** A constant read in code, as a capacity and in a `limit`, and a function passed by its name, are each found. */
    @Test
    void findsConstantsAndFunctionValues() {
        Frontend.Result r = compile(PROGRAM);
        SymbolIndex index = SymbolIndex.of(r.program());
        Source main = r.diags().source();
        assertEquals(List.of("1:7", "64:23", "65:20"), places(index, index.at(main, 1, 7)));
        assertEquals(List.of("30:4", "66:39", "71:45"), places(index, index.at(main, 30, 4)));
        assertEquals(List.of("24:28", "24:58"), places(index, index.at(main, 24, 28)));
        assertEquals(List.of("15:5", "50:14", "71:100"), places(index, index.at(main, 15, 5)));
        // The `_` of `for _ in 0..2` names nothing.
        assertNull(index.at(main, 68, 9));
    }

    private static List<String> places(SymbolIndex index, SymbolIndex.Occurrence o) {
        assertNotNull(o);
        List<String> out = new ArrayList<>();
        for (Span s : index.references(o.symbol(), true)) out.add(s.line() + ":" + s.col());
        return out;
    }
}
