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
        String line = ServeLog.callText(ServeLog.callEvent("t\u001b[31m", report));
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
