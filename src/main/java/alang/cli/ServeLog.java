package alang.cli;

import alang.util.Json;
import java.io.PrintStream;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The log of `alang serve`, on stderr: the one logger of the server, and the one class that writes to it (see
 * ArchitectureTest). Over stdio it is text, written as each entry's {@code text}; over --http it is one JSON
 * object a line, each entry's {@code event} with the time first. Everything `serve` reports once it has decided
 * where to log goes here: the program's diagnostics, each call, reloads, what a client was not told, and why
 * the server could not start.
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
            entry = text;
        } else {
            Map<String, Object> line = Json.obj("time", clock.get());
            line.putAll(event);
            entry = Json.write(line) + "\n";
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
        return new McpServer.Observer() {
            @Override
            public Object started(String tool) {
                return null;
            }

            @Override
            public void ended(Object token, String tool, Map<String, Object> report) {
                call(callEvent(tool, report));
            }
        };
    }

    /**
     * The log entry of a call of {@code tool} that ended with {@code report} (null: cancelled): its "outcome", "ok"
     * or the error's code, the steps it ran, and for an error its message and where it happened.
     */
    static Map<String, Object> callEvent(String tool, Map<String, Object> report) {
        Map<String, Object> e = Json.obj("event", "call", "tool", tool);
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
        return e;
    }

    /** {@link #callEvent} as a line of text: {@code alang: call `t`: R0004 at line 5: push to a full list, 8 steps}. */
    static String callText(Map<String, Object> event) {
        StringBuilder sb = new StringBuilder("alang: call `").append(event.get("tool")).append("`: ").append(event.get("outcome"));
        if (event.get("line") != null) {
            sb.append(" at ");
            if (event.get("file") != null) sb.append(event.get("file")).append(' ');
            sb.append("line ").append(event.get("line"));
        }
        if (event.get("message") != null) sb.append(": ").append(event.get("message"));
        if (event.get("steps") != null) sb.append(", ").append(event.get("steps")).append(" steps");
        if (event.get("ms") != null) sb.append(", ").append(event.get("ms")).append(" ms");
        return sb.append('\n').toString();
    }
}
