package alang.interp;

import static org.junit.jupiter.api.Assertions.*;

import alang.Harness;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.*;
import org.junit.jupiter.api.Test;

/** html_unescape's tables are written twice, for the interpreter and for the C backend: the two must be the same. */
class HtmlEntitiesTest {
    private static final String PRELUDE = Harness.read(Harness.ROOT.resolve("src/main/resources/alang/cgen/prelude.c"));

    private static String table(String opening) {
        int from = PRELUDE.indexOf(opening);
        assertTrue(from >= 0, "no " + opening + " in the prelude");
        return PRELUDE.substring(from + opening.length(), PRELUDE.indexOf("};", from));
    }

    @Test
    void theCBackendHasTheSameNames() {
        StringBuilder c = new StringBuilder();
        Matcher m = Pattern.compile("\\{\"(\\w+)\", (\\d+)\\}").matcher(table("al_html_names[] = {"));
        while (m.find()) c.append(m.group(1)).append(' ').append(m.group(2)).append(' ');
        assertEquals(HtmlEntities.NAMES, c.toString());
    }

    @Test
    void theCBackendReadsTheSameWindows1252() {
        List<Integer> c = new ArrayList<>();
        Matcher m = Pattern.compile("0x([0-9A-F]{4})").matcher(table("windows_1252[] = {"));
        while (m.find()) c.add(Integer.parseInt(m.group(1), 16));
        assertArrayEquals(HtmlEntities.WINDOWS_1252, c.stream().mapToInt(Integer::intValue).toArray());
        assertEquals(32, HtmlEntities.WINDOWS_1252.length);
    }

    /** The C backend finds a name by a binary search, and writes the result into a str of the capacity of the text. */
    @Test
    void namesAreInOrderAndNoShorterThanTheirCharacters() {
        String[] words = HtmlEntities.NAMES.split(" ");
        assertEquals(2 * 253, words.length);
        for (int i = 0; i < words.length; i += 2) {
            assertTrue(i == 0 || words[i - 2].compareTo(words[i]) < 0, words[i] + " is out of order");
            assertTrue(words[i].length() <= HtmlEntities.MAX_NAME, words[i]);
            int bytes = Character.toString(Integer.parseInt(words[i + 1])).getBytes(StandardCharsets.UTF_8).length;
            assertTrue(bytes <= words[i].length() + 2, words[i]);
        }
    }
}
