package alang.interp;

import static org.junit.jupiter.api.Assertions.*;

import alang.Harness;
import java.util.*;
import java.util.regex.*;
import org.junit.jupiter.api.Test;

/**
 * The Unicode tables are pinned in the source (tools/UnicodeTables.java writes them), once for the interpreter and once
 * for the C backend: the two copies must be the same, and on JDK 25, whose data is Unicode 16.0, they must say what
 * java.lang.Character says of every code point. A JDK of another Unicode may disagree; the tables stay as they are.
 */
class UnicodeTest {
    private static final List<String> TABLES = List.of("ALPHA", "DIGIT", "UPPER", "LOWER", "PUNCT", "SPACE", "TO_UPPER", "TO_LOWER");

    @Test
    void theCBackendHasTheSameTables() {
        String prelude = Harness.read(Harness.ROOT.resolve("src/main/resources/alang/cgen/prelude.c"));
        for (String name : TABLES) {
            Matcher m = Pattern.compile("al_uc_" + name.toLowerCase(Locale.ROOT) + "\\(uint32_t \\*n\\) \\{\\s*static const uint32_t t\\[\\] = \\{(.*?)\\};",
                Pattern.DOTALL).matcher(prelude);
            assertTrue(m.find(), "no table " + name + " in the prelude");
            List<Integer> c = new ArrayList<>();
            for (String v : m.group(1).split(",")) {
                String x = v.strip();
                if (x.isEmpty()) continue;
                c.add(x.startsWith("(uint32_t)-0x") ? -Integer.parseInt(x.substring(13), 16) : Integer.parseInt(x.substring(2), 16));
            }
            assertArrayEquals(Unicode.table(name), c.stream().mapToInt(Integer::intValue).toArray(), name);
        }
    }

    @Test
    void theTablesAreThoseOfUnicode16() {
        if (Runtime.version().feature() != 25) return;
        for (int cp = 0; cp <= 0x10FFFF; cp++) {
            int type = Character.getType(cp);
            assertEquals(Character.isLetter(cp), Unicode.isAlpha(cp), "is_alpha of " + cp);
            assertEquals(type == Character.DECIMAL_DIGIT_NUMBER, Unicode.isDigit(cp), "is_digit of " + cp);
            assertEquals(Character.isUpperCase(cp), Unicode.isUpper(cp), "is_upper of " + cp);
            assertEquals(Character.isLowerCase(cp), Unicode.isLower(cp), "is_lower of " + cp);
            assertEquals(Character.toUpperCase(cp), Unicode.toUpper(cp), "to_upper of " + cp);
            assertEquals(Character.toLowerCase(cp), Unicode.toLower(cp), "to_lower of " + cp);
            boolean punct = switch (type) {
                case Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION,
                     Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION,
                     Character.OTHER_PUNCTUATION, Character.MATH_SYMBOL, Character.CURRENCY_SYMBOL, Character.MODIFIER_SYMBOL,
                     Character.OTHER_SYMBOL -> true;
                default -> false;
            };
            assertEquals(punct, Unicode.isPunct(cp), "is_punct of " + cp);
        }
    }

    /** On ASCII, a u32 is classed as the u8 byte is, so a program may go through text by byte or by character. */
    @Test
    void asciiCodePointsAreClassedAsBytes() {
        for (int c = 0; c < 128; c++) {
            assertEquals(Stdlib.isAlpha(c), Unicode.isAlpha(c), "is_alpha " + c);
            assertEquals(Stdlib.isDigit(c), Unicode.isDigit(c), "is_digit " + c);
            assertEquals(Stdlib.isUpper(c), Unicode.isUpper(c), "is_upper " + c);
            assertEquals(Stdlib.isLower(c), Unicode.isLower(c), "is_lower " + c);
            assertEquals(Stdlib.isSpace(c), Unicode.isSpace(c), "is_space " + c);
            assertEquals(c > ' ' && c < 127 && !Stdlib.isAlpha(c) && !Stdlib.isDigit(c), Unicode.isPunct(c), "is_punct " + c);
            assertEquals(Stdlib.toUpper(c), Unicode.toUpper(c), "to_upper " + c);
            assertEquals(Stdlib.toLower(c), Unicode.toLower(c), "to_lower " + c);
        }
    }

    @Test
    void caseKeepsTheLengthOfTheText() {
        Meter m = new Meter(0);
        byte[] s = "ı ſ ɐ ß Kelvin K".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Values.StrV v = new Values.StrV(s, s.length);
        assertEquals(s.length, Stdlib.mapCase(v, 1, m).len);
        assertEquals(s.length, Stdlib.mapCase(v, 0, m).len);
        assertEquals("ı ſ ɐ ß KELVIN K", new String(Stdlib.mapCase(v, 1, m).b, 0, s.length, java.nio.charset.StandardCharsets.UTF_8));
    }
}
