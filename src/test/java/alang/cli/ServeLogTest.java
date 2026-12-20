package alang.cli;

import static org.junit.jupiter.api.Assertions.*;

import alang.util.Json;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The log of `alang serve`: what callers send reaches the operator's terminal only as visible text. */
class ServeLogTest {
    /**
     * A caller's argument quoted in a call's message (here a field name) cannot send escape sequences to the
     * terminal, nor start a line of its own that would pass for one of the server's.
     */
    @Test
    void aCallLineShowsWhatTheCallerSentAsText() {
        Map<String, Object> report = Json.obj("ok", false, "error", Json.obj("code", "bad_arguments",
            "message", "p: unknown field \"\u001b]0;pwned\u0007\u001b[2J\nalang: call `pay`: ok, 1 steps‮\""));
        String line = ServeLog.callText(ServeLog.callEvent("t\u001b[31m", null, report));
        assertEquals("alang: call `t\\u001b[31m`: bad_arguments: p: unknown field \"\\u001b]0;pwned\\u0007\\u001b[2J"
            + "\\u000aalang: call `pay`: ok, 1 steps\\u202e\"\n", line);
    }

    /**
     * What a client was not told, such as a host command's reply, which can repeat what a caller sent, is one line
     * of the log of text: it cannot add one that passes for a call the server made.
     */
    @Test
    void aWithheldEntryIsOneLine() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        McpServer server = new McpServer(null, null, 1000, null, 1, 1);
        server.logTo(ServeLog.text(new PrintStream(out, true, StandardCharsets.UTF_8)));
        server.withhold(Json.obj("event", "host_failure"), "host fn `fetch` failed: not JSON: <html>\nalang: call `pay`: ok, 1 steps");
        assertEquals("alang: host fn `fetch` failed: not JSON: <html>\\u000aalang: call `pay`: ok, 1 steps\n",
            out.toString(StandardCharsets.UTF_8));
    }

    /** A call's entry has its request id, to match it with the request, and the host fn calls it made. */
    @Test
    void aCallEntryHasItsIdAndHostCalls() {
        Map<String, Object> report = Json.obj("ok", true, "result", 1, "steps", 7,
            "host_calls", java.util.List.of(Json.obj("fn", "a"), Json.obj("fn", "b")));
        Map<String, Object> e = ServeLog.callEvent("t", 42L, report);
        assertEquals(42L, e.get("id"));
        assertEquals(2, e.get("host_calls"));
        assertEquals("alang: call `t`: ok, 7 steps, 2 host calls\n", ServeLog.callText(e));
        Map<String, Object> one = ServeLog.callEvent("t", null, Json.obj("ok", true, "steps", 1,
            "host_calls", java.util.List.of(Json.obj("fn", "a"))));
        assertFalse(one.containsKey("id"));
        assertEquals("alang: call `t`: ok, 1 steps, 1 host call\n", ServeLog.callText(one));
        assertFalse(ServeLog.callEvent("t", 1L, Json.obj("ok", true, "steps", 1, "host_calls", java.util.List.of()))
            .containsKey("host_calls"));
    }

    /** A caller chooses its request ids: one too long to log is cut short, a number as its text. */
    @Test
    void aLongIdIsCutShort() {
        assertEquals("abc", ServeLog.loggedId("abc"));
        assertNull(ServeLog.loggedId(null));
        String cut = (String) ServeLog.loggedId("x".repeat(1000));
        assertEquals(ServeLog.MAX_LOGGED_ID, cut.length());
        assertTrue(cut.endsWith("…"), cut);
        String big = (String) ServeLog.loggedId(new java.math.BigInteger("9".repeat(200)));
        assertEquals("9".repeat(ServeLog.MAX_LOGGED_ID - 1) + "…", big);
        // A pair of surrogates is never split.
        String emoji = (String) ServeLog.loggedId("a" + "😀".repeat(100));
        assertFalse(Character.isHighSurrogate(emoji.charAt(emoji.length() - 2)), emoji);
    }

    @Test
    void shortenedKeepsWhatFitsAndCutsTheRest() {
        assertEquals("abcd", ServeLog.shortened("abcd", 4));
        assertEquals("abc…", ServeLog.shortened("abcde", 4));
        assertEquals("a…", ServeLog.shortened("a😀😀", 3));
    }

    @Test
    void aLogOfTextKeepsLinesAndTabsButNoOtherControls() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ServeLog log = ServeLog.text(new PrintStream(out, true, StandardCharsets.UTF_8));
        log.log(Json.obj("event", "x"), "a\tb\r\nc\u009bd é\n");
        assertEquals("a\tb\\u000d\nc\\u009bd é\n", out.toString(StandardCharsets.UTF_8));
        assertSame("plain text", ServeLog.printable("plain text", false));
    }

    /**
     * JSON escapes C0 controls itself; the log escapes the rest a terminal acts on (DEL, C1 such as CSI, bidirectional
     * controls), which a request's percent-decoded path can carry, and the line is still the same JSON.
     */
    @Test
    void aJsonLogEscapesEveryControl() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ServeLog log = ServeLog.json(new PrintStream(out, true, StandardCharsets.UTF_8), () -> "T");
        String path = java.net.URI.create("http://h/a%1B%C2%9B2J%7F%E2%80%AEb").getPath();
        log.log(Json.obj("event", "x", "detail", "\u001b[2J\n", "path", path), "ignored");
        String line = out.toString(StandardCharsets.UTF_8);
        assertEquals("{\"time\": \"T\", \"event\": \"x\", \"detail\": \"\\u001b[2J\\n\", "
            + "\"path\": \"/a\\u001b\\u009b2J\\u007f\\u202eb\"}\n", line);
        assertEquals(path, ((Map<?, ?>) Json.parse(line.strip())).get("path"));
    }
}
