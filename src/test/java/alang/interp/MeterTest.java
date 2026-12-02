package alang.interp;

import static org.junit.jupiter.api.Assertions.*;

import alang.diag.*;
import java.io.*;
import java.net.URISyntaxException;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** The step budget: how work is counted, where an exhausted budget traps, and how a host stops a run. */
class MeterTest {

    private static final Source SRC = new Source("m.al", "a\nb\nc\n");

    private static Span at(int line) {
        return new Span(line, 1, 1, SRC);
    }

    @Test
    void each_step_counts_and_the_one_past_the_budget_traps_where_it_is() {
        Meter m = new Meter(3);
        m.step(at(1));
        m.step(at(2));
        m.step(at(3));
        assertEquals(3, m.steps());
        Trap t = assertThrows(Trap.class, () -> m.step(at(2)));
        assertEquals(Code.R0011, t.code);
        assertEquals(at(2), t.span);
        assertTrue(t.getMessage().contains("3 steps"), t.getMessage());
    }

    @Test
    void zero_means_no_budget() {
        Meter m = new Meter(0);
        for (int i = 0; i < 100_000; i++) m.step(at(1));
        m.units(Long.MAX_VALUE / 2);
        assertEquals(100_000 + Long.MAX_VALUE / 2 / Meter.UNITS_PER_STEP, m.steps());
    }

    @Test
    void units_add_up_to_steps_and_keep_the_remainder() {
        Meter m = new Meter(0);
        m.units(Meter.UNITS_PER_STEP - 1);
        assertEquals(0, m.steps());
        m.units(1);
        assertEquals(1, m.steps());
        m.bytes(3 * Meter.UNITS_PER_STEP + 5);
        assertEquals(4, m.steps());
        m.slots(Meter.UNITS_PER_STEP - 5);
        assertEquals(5, m.steps());
        // An element weighs ELEMENT units: UNITS_PER_STEP / ELEMENT of them make a step.
        m.elements(Meter.UNITS_PER_STEP / Meter.ELEMENT);
        assertEquals(6, m.steps());
    }

    @Test
    void work_on_data_traps_at_the_statement_that_does_it() {
        Meter m = new Meter(2);
        m.step(at(1));
        m.at(at(3));
        m.units(Meter.UNITS_PER_STEP);
        assertEquals(2, m.steps());
        Trap t = assertThrows(Trap.class, () -> m.bytes(Meter.UNITS_PER_STEP));
        assertEquals(Code.R0011, t.code);
        assertEquals(at(3), t.span);
        assertEquals(at(3), m.at());
    }

    @Test
    void held_work_is_counted_but_traps_only_on_release() {
        Meter m = new Meter(1);
        m.step(at(1));
        m.hold();
        m.bytes(10 * Meter.UNITS_PER_STEP);
        assertEquals(11, m.steps());
        assertEquals(Code.R0011, assertThrows(Trap.class, m::release).code);
    }

    @Test
    void stop_ends_the_run_at_its_next_step_and_keeps_the_first_reason() {
        Meter m = new Meter(0);
        m.step(at(1));
        m.stop("timeout", "ran out of time");
        m.stop("cancelled", "no longer wanted");
        Stopped s = assertThrows(Stopped.class, () -> m.step(at(2)));
        assertEquals("timeout", s.code);
        assertEquals("ran out of time", s.getMessage());
        // It stays stopped: work on data stops it too.
        assertThrows(Stopped.class, () -> m.units(Meter.UNITS_PER_STEP));
    }

    @Test
    void a_stop_from_another_thread_is_seen() throws Exception {
        Meter m = new Meter(0);
        Thread t = new Thread(() -> m.stop("cancelled", "bye"));
        t.start();
        t.join(10_000);
        assertFalse(t.isAlive());
        assertEquals("cancelled", assertThrows(Stopped.class, () -> m.step(at(1))).code);
    }

    @Test
    void writing_a_float_costs_more_the_further_its_exponent_is_from_zero() {
        assertEquals(Meter.INT_TEXT, Meter.floatText(0.0));
        assertEquals(Meter.INT_TEXT, Meter.floatText(-0.0));
        assertEquals(Meter.INT_TEXT, Meter.floatText(Double.NaN));
        assertEquals(Meter.INT_TEXT, Meter.floatText(Double.NEGATIVE_INFINITY));
        assertEquals(2816, Meter.floatText(1.0));
        assertEquals(Meter.floatText(1e100), Meter.floatText(-1e100));
        assertTrue(Meter.floatText(1e300) > Meter.floatText(1e10));
        assertTrue(Meter.floatText(Double.MIN_VALUE) > Meter.floatText(1e-10));
        assertEquals(2816 + 22L * 1023, Meter.floatText(Double.MAX_VALUE));
    }

    /**
     * HotSpot does not compile a method of more than 8000 bytes of bytecode (-XX:HugeMethodLimit): it runs
     * interpreted, many times slower than the steps it is charged, so that the budget no longer bounds the time a
     * run takes. Every method of the interpreter must stay below it; split one that grows past it.
     */
    @Test
    void every_method_of_the_interpreter_is_small_enough_for_the_jit_to_compile() throws IOException, URISyntaxException {
        Path dir = Path.of(Interpreter.class.getResource("Interpreter.class").toURI()).getParent();
        List<String> huge = new ArrayList<>();
        int methods = 0;
        try (Stream<Path> classes = Files.list(dir)) {
            for (Path c : classes.filter(f -> f.toString().endsWith(".class")).sorted().toList()) {
                for (Map.Entry<String, Integer> m : codeLengths(Files.readAllBytes(c)).entrySet()) {
                    methods++;
                    if (m.getValue() >= 8000) huge.add(c.getFileName() + " " + m.getKey() + ": " + m.getValue() + " bytes");
                }
            }
        }
        assertTrue(methods > 300, "found only " + methods + " methods in " + dir);
        assertTrue(huge.isEmpty(), () -> "too large for HotSpot to compile: " + huge);
    }

    /** The bytecode length of each method of a class file with code, by its name and descriptor (JVMS §4). */
    private static Map<String, Integer> codeLengths(byte[] classFile) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(classFile));
        assertEquals(0xCAFEBABE, in.readInt());
        in.readUnsignedShort();
        in.readUnsignedShort();
        int count = in.readUnsignedShort();
        String[] utf8 = new String[count];
        for (int i = 1; i < count; i++) {
            int tag = in.readUnsignedByte();
            switch (tag) {
                case 1 -> utf8[i] = in.readUTF();
                case 7, 8, 16, 19, 20 -> in.skipNBytes(2);
                case 15 -> in.skipNBytes(3);
                case 3, 4, 9, 10, 11, 12, 17, 18 -> in.skipNBytes(4);
                case 5, 6 -> {
                    in.skipNBytes(8);
                    i++;  // a long or a double takes two entries
                }
                default -> fail("unknown constant pool tag " + tag);
            }
        }
        in.skipNBytes(6);
        in.skipNBytes(2L * in.readUnsignedShort());
        Map<String, Integer> lengths = new TreeMap<>();
        for (int kind = 0; kind < 2; kind++) {  // the fields, then the methods
            int members = in.readUnsignedShort();
            for (int m = 0; m < members; m++) {
                in.skipNBytes(2);
                String name = utf8[in.readUnsignedShort()] + utf8[in.readUnsignedShort()];
                int attributes = in.readUnsignedShort();
                for (int a = 0; a < attributes; a++) {
                    String attribute = utf8[in.readUnsignedShort()];
                    int length = in.readInt();
                    if (kind == 1 && attribute.equals("Code")) {
                        in.skipNBytes(4);
                        int code = in.readInt();
                        lengths.put(name, code);
                        in.skipNBytes(length - 8L);
                    } else {
                        in.skipNBytes(length);
                    }
                }
            }
        }
        return lengths;
    }
}
