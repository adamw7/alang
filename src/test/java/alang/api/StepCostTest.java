package alang.api;

import static org.junit.jupiter.api.Assertions.*;

import alang.util.Json;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * The builtins whose work outgrew what the step budget charged for it, which let a tool call run for many times the
 * time its steps promise: each now costs, in steps, about what it takes. Each test compares two calls that differ
 * only in how much work the builtin does, so the difference is the builtin's alone. A unit is 1/128 of a step
 * (alang.interp.Meter).
 */
class StepCostTest {
    private static final String PROGRAM = """
        /// hash
        tool fn h(s: str[20000]) -> i64 {
            return i64(hash(s) % 7);
        }

        /// eq_ignore_case
        tool fn ic(s: str[20000]) -> bool {
            return eq_ignore_case(s, s);
        }

        /// capitalize
        tool fn caps(s: str[20000]) -> i64 {
            let c: str[20000] = capitalize(s);
            return len(c);
        }

        /// hex_decode
        tool fn unhex(s: str[20000]) -> bool {
            let o: Option<str[20000]> = hex_decode(s);
            return is_some(o);
        }

        /// keys
        tool fn ks(m: map[i64, i64; 4096]) -> i64 {
            let k: list[i64; 4096] = keys(m);
            return len(k);
        }

        /// last_index_of
        tool fn li(s: str[20000], p: str[1000]) -> i64 {
            return last_index_of(s, p);
        }

        /// from_json
        tool fn fj(s: str[60000]) -> bool {
            let o: Option<list[f64; 4096]> = from_json(s);
            return is_some(o);
        }

        /// to_json
        tool fn tj(xs: list[f64; 4096]) -> i64 {
            let j: str[100000] = to_json(xs);
            return len(j);
        }
        """;

    private static final Program P = compile();

    private static Program compile() {
        Compilation c = Alang.compile("costs.al", PROGRAM);
        assertTrue(c.ok(), c::diagnosticsText);
        return c.program();
    }

    /** The steps of calling {@code tool} with {@code args}, which must succeed. */
    private static long steps(String tool, Map<String, Object> args) {
        CallResult r = P.call(tool, Json.write(args));
        assertTrue(r.ok(), r::toJson);
        return r.steps();
    }

    private static long difference(String tool, Map<String, Object> small, Map<String, Object> large) {
        return steps(tool, large) - steps(tool, small);
    }

    /** Asserts that {@code steps} is at least {@code units} units, and not more than twice that. */
    private static void costs(long units, long steps, String what) {
        long least = units / 128;
        assertTrue(steps >= least && steps <= 2 * least + 2, what + " cost " + steps + " steps, expected " + least + " to " + (2 * least + 2));
    }

    @Test
    void a_byte_that_a_builtin_handles_on_its_own_costs_six_units() {
        Map<String, Object> small = Map.of("s", "ab".repeat(500));
        Map<String, Object> large = Map.of("s", "ab".repeat(8500));
        for (String tool : List.of("h", "ic", "caps", "unhex")) costs(16000 * 6, difference(tool, small, large), tool);
    }

    @Test
    void keys_costs_an_element_for_each_entry() {
        List<Object> few = new ArrayList<>();
        List<Object> many = new ArrayList<>();
        for (long i = 0; i < 4000; i++) {
            if (i < 100) few.add(List.of(i, i));
            many.add(List.of(i, i));
        }
        costs(3900 * 16, difference("ks", Map.of("m", few), Map.of("m", many)), "keys");
    }

    @Test
    void last_index_of_costs_the_bytes_it_compares_at_each_position() {
        // At each position the first 600 bytes match, then the 601st does not: 600 positions more look at 601 bytes.
        String pattern = "a".repeat(600) + "b";
        long steps = difference("li", Map.of("s", "a".repeat(1000), "p", pattern), Map.of("s", "a".repeat(1600), "p", pattern));
        costs(600L * (16 + 601), steps, "last_index_of");
    }

    @Test
    void from_json_costs_each_value_and_each_digit_and_power_of_ten() {
        costs(3000 * (384 + 8 + 2 * 128 / 128), difference("fj", Map.of("s", "[1]"), Map.of("s", "[" + "1, ".repeat(3000) + "1]")), "values");
        // e-300 moves the point 300 places: as far as reading takes time, it is 300 digits more.
        costs(300 * 8, difference("fj", Map.of("s", "[3.14e-0]"), Map.of("s", "[3.14e-300]")), "an exponent");
    }

    @Test
    void to_json_costs_each_float_once_for_each_digit_it_tries() {
        // 1.0 is found at the first digit; pi needs 16, each rounding its exact value once (2816 + 22 units for pi).
        long steps = difference("tj", Map.of("xs", List.of(1.0)), Map.of("xs", List.of(Math.PI)));
        costs(15 * (2816 + 22), steps, "pi");
        // Writing a value costs 144 units besides its digits (one try for 1.0: 2816 units) and its bytes ("1.0, ").
        List<Object> ones = new ArrayList<>(Collections.nCopies(2000, 1.0));
        costs(1999 * (144 + 2816 + 5), difference("tj", Map.of("xs", List.of(1.0)), Map.of("xs", ones)), "values");
    }

    /** The same work on a str of a small and of a large capacity: %d stands for the capacity. */
    private static final String TEXT = """
        /// Every way to make a str out of another.
        tool fn work(s: str[%1$d]) -> i64 {
            var n: i64 = 0;
            for raw in split(s, '\\n') {
                let line: str[%1$d] = trim(raw);
                let bare: str[%1$d] = trim(line, "-");
                let up: str[%1$d] = to_upper(bare);
                let cut: str[%1$d] = up[0..min(len(up), 3)];
                let chars: str[%1$d] = slice_chars(up, 0, min(char_count(up), 2));
                let short: str[%1$d] = truncate(up, 5, ".");
                let swapped: str[%1$d] = replace(up, "A", "b");
                let matched: str[%1$d] = re_replace(up, "[A-C]", "x");
                let joined: str[%1$d] = join([cut, chars], "+");
                let spaced: str[%1$d] = collapse_space(html_unescape(strip_prefix(joined, "A")));
                let written: str[%1$d] = f"{short}{swapped}";
                let number: str[%1$d] = str[%1$d](n);
                var parts: list[str[%1$d]; 4] = [];
                let fits: bool = try_split(mut parts, matched, 'x');
                var fields: list[str[%1$d]; 4] = [];
                let read: bool = try_split_csv(mut fields, spaced, ',');
                if let Option.Some((a, b)) = split_once(written, 'b') {
                    n += len(a) + len(b);
                }
                if fits and read {
                    n += len(parts) + len(fields) + len(number);
                }
            }
            return n;
        }
        """;

    private static Program program(String source) {
        Compilation c = Alang.compile("text.al", source);
        assertTrue(c.ok(), c::diagnosticsText);
        return c.program();
    }

    @Test
    void text_costs_its_length_whatever_its_capacity() {
        String args = Json.write(Map.of("s", " -abc- \n".repeat(50)));
        CallResult small = program(TEXT.formatted(1000)).call("work", args);
        CallResult large = program(TEXT.formatted(100000)).call("work", args);
        assertTrue(small.ok(), small::toJson);
        assertEquals(small.toJson(), large.toJson());
    }

    @Test
    void trimming_each_line_of_a_large_input_stays_within_the_default_budget() {
        // 15 000 lines of a str[1048576]: charged by its capacity, each trim cost 8192 steps, 123 million in all.
        Program p = program("""
            /// Counts the lines that hold a bar.
            tool fn bars(s: str[1048576]) -> i64 {
                var n: i64 = 0;
                for line in split(s, '\\n') {
                    if contains(trim(line), " | ") {
                        n += 1;
                    }
                }
                return n;
            }
            """);
        CallResult r = p.call("bars", Json.write(Map.of("s", " src/a/file.al | 12 ++++-----\n".repeat(15000))));
        assertTrue(r.ok(), r::toJson);
        assertEquals("15000", r.resultJson());
        assertTrue(r.steps() < 200_000, r::toJson);
    }

    @Test
    void the_steps_do_not_tell_how_long_a_secret_is() {
        Program p = program("""
            /// The key.
            host fn key() -> Secret<str[4096]>;
            /// Sends it.
            host fn send(keys: list[Secret<str[4096]>; 4]) -> bool;

            struct Login { name: str[16], key: Secret<str[4096]> }

            fn passed(l: Login) -> Secret<str[4096]> {
                let again: Login = l;
                return again.key;
            }

            /// Copies, keeps and passes the key in every kind of value.
            tool fn use_key() -> bool {
                let k: Secret<str[4096]> = key();
                var kept: list[Secret<str[4096]>; 4] = [k, k];
                push(mut kept, passed(Login(name: "ann", key: k)));
                let some: Option<Secret<str[4096]>> = first(kept);
                let pair: (Secret<str[4096]>, i64) = (unwrap_or(some, k), 1);
                let same: bool = secret_eq(pair.0, k);
                return send(kept) and same;
            }
            """);
        Set<Long> steps = new HashSet<>();
        for (int n : new int[] {0, 1, 40, 4096}) {
            Host host = (name, args) -> name.equals("key") ? Json.write("k".repeat(n)) : "true";
            CallResult r = p.call("use_key", "{}", CallOptions.defaults().host(host));
            assertTrue(r.ok(), r::toJson);
            steps.add(r.steps());
        }
        assertEquals(1, steps.size(), "steps by the secret's length: " + steps);
    }
}
