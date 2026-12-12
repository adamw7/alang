package alang.api;

import static org.junit.jupiter.api.Assertions.*;

import alang.util.Json;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * trim, trim_start and trim_end whose result is only read (by len, a conversion, a narrowing, parse_i64 and the like,
 * or a match with literal arms) are worked out without a str of the capacity of their argument. The values, the traps
 * and the steps must be those of the same trim stored in a variable first, which takes one statement more.
 */
class TrimReadTest {
    private static final String PROGRAM = """
        /// read
        tool fn read(s: str[4096]) -> list[i64; 8] {
            var out: list[i64; 8] = [];
            push(mut out, len(trim(s)));
            push(mut out, len(trim_start(s)));
            push(mut out, len(trim_end(s)));
            push(mut out, unwrap_or(parse_i64(trim(s)), -1));
            push(mut out, if is_int(trim(s)) then 1 else 0);
            push(mut out, i64(unwrap_or(parse_f64(trim(s)), -1.0)));
            push(mut out, len(str[16](trim(s))));
            push(mut out, match trim(s) { "yes" | "y" => 1, "no" => 2, _ => 3 });
            return out;
        }

        /// stored
        tool fn stored(s: str[4096]) -> list[i64; 8] {
            var out: list[i64; 8] = [];
            let a: str[4096] = trim(s);
            push(mut out, len(a));
            let b: str[4096] = trim_start(s);
            push(mut out, len(b));
            let c: str[4096] = trim_end(s);
            push(mut out, len(c));
            let d: str[4096] = trim(s);
            push(mut out, unwrap_or(parse_i64(d), -1));
            let e: str[4096] = trim(s);
            push(mut out, if is_int(e) then 1 else 0);
            let f: str[4096] = trim(s);
            push(mut out, i64(unwrap_or(parse_f64(f), -1.0)));
            let g: str[4096] = trim(s);
            push(mut out, len(str[16](g)));
            let h: str[4096] = trim(s);
            push(mut out, match h { "yes" | "y" => 1, "no" => 2, _ => 3 });
            return out;
        }

        /// A match arm that binds the trimmed str keeps it, at its capacity.
        tool fn bound(s: str[4096]) -> i64 {
            match trim(s) {
                "x" => { return 0; }
                t => { return cap(t) + len(t); }
            }
        }

        /// A conversion that fails quotes the trimmed text.
        tool fn convert(s: str[4096]) -> i64 {
            return i64(trim(s));
        }
        """;

    private static final Program P = compile();

    private static Program compile() {
        Compilation c = Alang.compile("trim.al", PROGRAM);
        assertTrue(c.ok(), c::diagnosticsText);
        return c.program();
    }

    private static CallResult call(String tool, String s) {
        return P.call(tool, Json.write(Map.of("s", s)));
    }

    @Test
    void a_trim_that_is_only_read_gives_the_values_and_steps_of_one_stored_first() {
        for (String s : List.of("", "   ", " 42 ", "\t-7\n", "  yes", "no  ", " y ", "  2.5e1  ", " 0016 ")) {
            CallResult read = call("read", s);
            CallResult stored = call("stored", s);
            assertTrue(read.ok(), read::toJson);
            assertTrue(stored.ok(), stored::toJson);
            assertEquals(stored.resultJson(), read.resultJson(), s);
            // The stored version runs one `let` statement more for each of the eight trims.
            assertEquals(stored.steps() - 8, read.steps(), s);
        }
        // Too long for str[16]: both trap where they narrow it, after the same work.
        CallResult read = call("read", " a long sentence, longer than sixteen ");
        CallResult stored = call("stored", " a long sentence, longer than sixteen ");
        assertEquals("R0004", read.errorCode(), read::toJson);
        assertEquals("R0004", stored.errorCode(), stored::toJson);
        assertEquals(stored.steps() - 7, read.steps());
    }

    @Test
    void a_match_that_binds_the_trimmed_str_still_gets_it_at_its_capacity() {
        CallResult r = call("bound", "  abc  ");
        assertTrue(r.ok(), r::toJson);
        assertEquals("4099", r.resultJson());
    }

    @Test
    void a_conversion_that_fails_quotes_the_trimmed_text() {
        CallResult r = call("convert", "  12x  ");
        assertFalse(r.ok());
        assertTrue(r.toJson().contains("cannot convert \\\"12x\\\" to i64"), r::toJson);
    }
}
