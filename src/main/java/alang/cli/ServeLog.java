package alang.cli;

import alang.util.Json;
import java.io.PrintStream;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The log of `alang serve`, on stderr: the one logger of the server, and the one class that writes to it (see
 * ArchitectureTest). Over stdio it is text, written as each entry's {@code text}; over --http it is one JSON
 * object a line, each entry's {@code event} with the time first. Everything `serve` reports once it has decided
 * where to log goes here: the program's diagnostics, each call, reloads, what a client was not told, and why
 * the server could not start. Either way, no control character a caller sent reaches the terminal as one.
 *
 * <p>It reads no clock: the JSON log gets the time from the supplier it is given, which only the HTTP transport
 * makes ({@link HttpTransport#jsonLog}).
 */
final class ServeLog implements McpServer.Log {
    private final PrintStream out;
    /** The time of an entry, for a JSON log; null for a log of text. */
    private final Supplier<String> clock;

    private ServeLog(PrintStream out, Supplier<String> clock) {
        this.out = out;
        this.clock = clock;
    }

    /** A log of text on {@code out}. */
    static ServeLog text(PrintStream out) {
        return new ServeLog(out, null);
    }

    /** A log of one JSON object a line on {@code out}, each with "time" from {@code clock} first. */
    static ServeLog json(PrintStream out, Supplier<String> clock) {
        return new ServeLog(out, clock);
    }

    /** Whether this log is JSON lines. */
    boolean isJson() {
        return clock != null;
    }

    /** Writes {@code event} (a JSON log) or {@code text} (a log of text, whole lines), at once: entries never mix. */
    @Override
    public void log(Map<String, Object> event, String text) {
        String entry;
        if (clock == null) {
            entry = text == null ? null : printable(text, true);
        } else {
            Map<String, Object> line = Json.obj("time", clock.get());
            line.putAll(event);
            // JSON escapes C0 controls but not DEL, C1 or bidirectional controls, which a request's (decoded) path or
            // a caller's argument can carry to whoever follows the log in a terminal; escaped, the line is still JSON.
            entry = printable(Json.write(line), false) + "\n";
        }
        if (entry == null || entry.isEmpty()) return;
        synchronized (out) {
            out.print(entry);
            out.flush();
        }
    }

    /** Logs a call: {@code event} as {@link #callEvent} makes it, perhaps with "ms" added. */
    void call(Map<String, Object> event) {
        log(event, callText(event));
    }

    /** An observer that logs each call that ends, as a server over stdio does. */
    McpServer.Observer calls() {
        return (token, tool, id, report) -> call(callEvent(tool, id, report));
    }

    /** The longest request id logged whole; a longer one, which a caller chooses, is cut to this many characters. */
    static final int MAX_LOGGED_ID = 64;

    /**
     * Request {@code id} as the log gives it: a number or string as it came, but one longer than {@link #MAX_LOGGED_ID}
     * cut short and ending in "…", so that a caller cannot make each entry huge; null for none (a notification).
     */
    static Object loggedId(Object id) {
        if (id == null) return null;
        String written = id instanceof String s ? s : Json.write(id);
        return written.length() <= MAX_LOGGED_ID ? id : shortened(written, MAX_LOGGED_ID);
    }

    /**
     * {@code text} if it has at most {@code max} characters, else its first {@code max - 1} (one fewer, rather than
     * half a surrogate pair) and "…": what a caller chose, such as a request id, cannot make an entry huge.
     */
    static String shortened(String text, int max) {
        if (text.length() <= max) return text;
        int end = max - 1;
        if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end) + "…";
    }

    /**
     * The log entry of a call of {@code tool}, for the request {@code id}, that ended with {@code report} (null:
     * cancelled): its "id" (as {@link #loggedId} gives it), so that it can be matched with its request; its "outcome",
     * "ok" or the error's code; the steps it ran and the host fn calls it made; and for an error its message and
     * where it happened.
     */
    static Map<String, Object> callEvent(String tool, Object id, Map<String, Object> report) {
        Map<String, Object> e = Json.obj("event", "call", "tool", tool);
        Object logged = loggedId(id);
        if (logged != null) e.put("id", logged);
        if (report == null) {
            e.put("outcome", "cancelled");
            return e;
        }
        if (report.get("ok") == Boolean.TRUE) {
            e.put("outcome", "ok");
        } else if (report.get("error") instanceof Map<?, ?> err) {
            e.put("outcome", err.get("code") instanceof String c ? c : "error");
            if (err.get("message") instanceof String m) e.put("message", m);
            if (err.get("file") instanceof String f) e.put("file", f);
            if (err.get("line") instanceof Number n) e.put("line", n);
        } else {
            e.put("outcome", "error");
        }
        if (report.get("steps") instanceof Number n) e.put("steps", n);
        if (report.get("host_calls") instanceof List<?> calls && !calls.isEmpty()) e.put("host_calls", calls.size());
        return e;
    }

    /**
     * {@link #callEvent} as one line of text: {@code alang: call `t`: R0004 at line 5: push to a full list, 8 steps},
     * then {@code , 2 host calls} if it made any. It leaves out the request id, which the log of JSON has.
     * Its message can quote the caller's arguments, so a line break in it is escaped too: a caller cannot add lines.
     */
    static String callText(Map<String, Object> event) {
        StringBuilder sb = new StringBuilder("alang: call `").append(printable(String.valueOf(event.get("tool")), false))
            .append("`: ").append(event.get("outcome"));
        if (event.get("line") != null) {
            sb.append(" at ");
            if (event.get("file") != null) sb.append(printable(String.valueOf(event.get("file")), false)).append(' ');
            sb.append("line ").append(event.get("line"));
        }
        if (event.get("message") != null) sb.append(": ").append(printable(String.valueOf(event.get("message")), false));
        if (event.get("steps") != null) sb.append(", ").append(event.get("steps")).append(" steps");
        if (event.get("host_calls") instanceof Number n) {
            sb.append(", ").append(n).append(n.longValue() == 1 ? " host call" : " host calls");
        }
        if (event.get("ms") != null) sb.append(", ").append(event.get("ms")).append(" ms");
        return sb.append('\n').toString();
    }

    /**
     * {@code text} safe to write to a terminal: each control character (C0 but tab and, if {@code newlines}, line
     * feed; DEL; C1) and each Unicode bidirectional control written as {@code \}{@code u} and four hex digits. A log
     * of text quotes what callers sent, which must not move the cursor, retitle the window, clear the screen or
     * reorder what is shown.
     */
    static String printable(String text, boolean newlines) {
        StringBuilder sb = null;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            boolean hidden = (c < 0x20 && c != '\t' && !(c == '\n' && newlines)) || (c >= 0x7f && c <= 0x9f)
                || c == '؜' || c == '‎' || c == '‏' || (c >= '‪' && c <= '‮')
                || (c >= '⁦' && c <= '⁩');
            if (hidden && sb == null) sb = new StringBuilder(text.length() + 16).append(text, 0, i);
            if (hidden) {
                sb.append(String.format(java.util.Locale.ROOT, "\\u%04x", (int) c));
            } else if (sb != null) {
                sb.append(c);
            }
        }
        return sb == null ? text : sb.toString();
    }
}
