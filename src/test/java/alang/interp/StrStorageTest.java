package alang.interp;

import static org.junit.jupiter.api.Assertions.*;

import alang.api.*;
import alang.interp.Values.*;
import alang.types.Type;
import alang.util.Json;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A str keeps the bytes of its text, not of its capacity: a str[4096] holding "ok" takes 2 bytes of the heap, and grows
 * only as the str does. Values and traps are those of a str that always took its full capacity, which still bounds it;
 * its steps are those of its text, but in a secret, where they are those of its capacity.
 */
class StrStorageTest {

    private static StrV str(String s, int cap) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        return StrV.of(b, b.length, cap);
    }

    private static String text(StrV s) {
        return new String(s.b, 0, s.len, StandardCharsets.UTF_8);
    }

    @Test
    void a_str_holds_its_text_and_not_its_capacity() {
        StrV s = str("ok", 4096);
        assertEquals(2, s.b.length);
        assertEquals(4096, s.cap);
        assertEquals(0, StrV.empty(4096).b.length);

        StrV wider = (StrV) Values.coerce(s, new Type.Str(8192), new Meter(0));
        assertEquals(8192, wider.cap);
        assertEquals(2, wider.b.length);
        assertEquals("ok", text(wider));

        StrV copy = (StrV) Values.copy(s, new Meter(0));
        assertNotSame(s.b, copy.b);
        assertEquals(2, copy.b.length);
        assertEquals(4096, copy.cap);
    }

    @Test
    void copying_a_str_costs_its_text_and_not_its_capacity() {
        Meter m = new Meter(0);
        Values.copy(str("ok", 4096), m);
        // An element for the str, and a unit for each byte of its text.
        assertEquals(Meter.ELEMENT + 2, m.spent());

        m = new Meter(0);
        Values.coerce(str("ok", 4096), new Type.Str(8192), m);
        assertEquals(2, m.spent());
    }

    @Test
    void copying_a_str_in_a_secret_costs_its_capacity() {
        for (String text : new String[] {"", "ok", "k".repeat(4096)}) {
            Meter m = new Meter(0);
            Object secret = new SecretV(new Object[] {str(text, 4096)});
            // In a struct, as a program may keep it; and a copy of the copy is as secret as the first.
            Object copy = Values.copy(Values.copy(new StructV(new Object[] {secret}), new Meter(0)), m);
            assertInstanceOf(SecretV.class, ((StructV) copy).fields[0]);
            // The struct and its field, the secret and its value, and the str: five elements, and its capacity.
            assertEquals(5 * Meter.ELEMENT + 4096, m.spent(), text);
        }
    }

    @Test
    void room_grows_a_str_up_to_its_capacity_and_keeps_its_text() {
        StrV s = str("abc", 1000);
        int grows = 0;
        byte[] last = s.b;
        for (int n = 4; n <= 1000; n++) {
            s.room(n)[s.len++] = 'x';
            assertTrue(s.b.length >= n && s.b.length <= 1000, "room " + s.b.length + " for " + n);
            if (s.b != last) grows++;
            last = s.b;
        }
        assertEquals("abc", text(s).substring(0, 3));
        assertEquals(1000, s.len);
        // By half again or more each time: a str built a byte at a time is copied a few times, not once a byte.
        assertTrue(grows < 20, grows + " grows");
    }

    @Test
    void a_sink_writes_up_to_the_capacity_and_counts_the_rest() {
        StrV s = str("ab", 5);
        Interpreter.StrSink sink = new Interpreter.StrSink(s);
        sink.write("cdefg".getBytes(StandardCharsets.UTF_8), 0, 5);
        sink.write('h');
        assertEquals(6, sink.count);
        assertEquals(5, s.b.length);
        assertEquals("abcde", new String(s.b, StandardCharsets.UTF_8));
        assertEquals(2, s.len);
    }

    private static final String PROGRAM = """
        /// Fills a str[8] one way or another, then goes one byte past it. The caller gives the start (or "ab"):
        /// known, the trap would be an error (E0901).
        tool fn overfill(how: i64, start: str[2] = "ab") -> str[8] {
            var s: str[8] = start;
            if how == 0 {
                for i in 0..7 { push(mut s, u8(99)); }
            } else if how == 1 {
                for i in 0..7 { push_char(mut s, 233); }
            } else if how == 2 {
                for i in 0..7 { append(mut s, "cd"); }
            } else if how == 3 {
                for i in 0..7 { insert(mut s, 1, u8(122)); }
            } else {
                for i in 0..7 { push_le(mut s, u16(25185)); }
            }
            return s;
        }

        /// The str[4096]s are kept, each holding a few bytes.
        tool fn many(n: i64) -> i64
            requires n >= 0 and n <= 1000
        {
            var names: list[str[4096]; 1000] = [];
            for i in 0..n {
                let name: str[4096] = f"name {i}";
                push(mut names, name);
            }
            var total: i64 = 0;
            for s in names {
                total += len(s) + cap(s);
            }
            return total;
        }
        """;

    private static final Program P = compile();

    private static Program compile() {
        Compilation c = Alang.compile("storage.al", PROGRAM);
        assertTrue(c.ok(), c::diagnosticsText);
        return c.program();
    }

    @Test
    void a_str_that_grows_past_its_capacity_traps_as_before() {
        for (int how = 0; how <= 4; how++) {
            CallResult r = P.call("overfill", Json.write(Map.of("how", how)));
            assertFalse(r.ok(), "overfill(" + how + ") should trap: " + r.toJson());
            assertEquals("R0004", r.errorCode(), r::toJson);
        }
    }

    @Test
    void many_strs_of_a_large_capacity_keep_their_capacity() {
        CallResult r = P.call("many", "{\"n\": 1000}");
        assertTrue(r.ok(), r::toJson);
        // "name 0" .. "name 999": 10 of 6 bytes, 90 of 7, 900 of 8; and 1000 capacities of 4096.
        assertEquals(String.valueOf(10 * 6 + 90 * 7 + 900 * 8 + 1000 * 4096L), r.resultJson());
    }
}
