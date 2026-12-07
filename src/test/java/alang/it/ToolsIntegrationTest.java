package alang.it;

import static org.junit.jupiter.api.Assertions.*;

import alang.Harness;
import alang.util.Json;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tools as an agent host reaches them through the packaged jar: their definitions, a call with arguments on the
 * command line or on stdin, host fns answered by a real command and then replayed from the report, and the same
 * tools served over MCP, on stdio and over HTTP with a token.
 */
@Timeout(120)
class ToolsIntegrationTest {
    @TempDir
    Path dir;

    private static final Path EXAMPLES = Harness.ROOT.resolve("examples");

    private static final String ORDER = "{\"sku\": \"B-200\", \"quantity\": 2}";

    private static final String ACCEPTED = "{\"ok\": true, \"result\": {\"Accepted\": [7998]}, \"stdout\": \"\", \"steps\": 44}\n";

    @Test
    void definitionsDescribeWhatACallAccepts() {
        Alang.Result r = Alang.run(EXAMPLES, "tools", "inventory.al");
        assertEquals(0, r.code(), r::toString);
        Map<String, Map<?, ?>> tools = new TreeMap<>();
        for (Object t : (List<?>) r.json()) tools.put((String) ((Map<?, ?>) t).get("name"), (Map<?, ?>) t);
        Map<?, ?> order = tools.get("place_order");
        assertNotNull(order, r::toString);
        assertTrue(((String) order.get("description")).contains("Requires: quantity > 0"), r::toString);
        Map<?, ?> schema = (Map<?, ?>) order.get("input_schema");
        assertEquals(Set.of("sku", "quantity"), ((Map<?, ?>) schema.get("properties")).keySet(), r::toString);

        // What the definition promises, a call keeps: a call that meets it succeeds, one that breaks it traps.
        assertEquals(new Alang.Result(0, ACCEPTED, ""), Alang.run(EXAMPLES, "call", "inventory.al", "place_order", ORDER));
        Alang.Result broken = Alang.run(EXAMPLES, "call", "inventory.al", "place_order", "{\"sku\": \"B-200\", \"quantity\": 0}");
        assertEquals(1, broken.code(), broken::toString);
        assertEquals("R0006", ((Map<?, ?>) broken.object().get("error")).get("code"), broken::toString);
    }

    @Test
    void argumentsOnStdinGiveTheSameCall() {
        assertEquals(new Alang.Result(0, ACCEPTED, ""), Alang.runWithInput(EXAMPLES, ORDER + "\n", "call", "inventory.al", "place_order", "-"));
    }

    @Test
    void aHostCommandAnswersAndItsReportReplays() {
        Assumptions.assumeTrue(Alang.available("python3", "--version"), "examples/orders_host.py needs python3");
        String args = "{\"lines\": [{\"sku\": \"tea\", \"qty\": 2}, {\"sku\": \"gold\", \"qty\": 1}]}";
        Alang.Result live = Alang.run(EXAMPLES, "call", "orders.al", "quote", args, "--hosts", "orders.hosts.json");
        assertEquals(0, live.code(), live::toString);
        Map<?, ?> report = live.object();
        assertEquals("{\"total_cents\": 700, \"unknown\": [\"gold\"], \"note\": null}", Alang.text(report.get("result")),
            live::toString);
        assertEquals("[{\"fn\": \"price\", \"args\": {\"sku\": \"tea\"}, \"result\": 350}, "
                + "{\"fn\": \"price\", \"args\": {\"sku\": \"gold\"}, \"result\": null}]",
            Alang.text(report.get("host_calls")), live::toString);

        // The recording answers the same calls again, with no host to ask.
        Path recording = Alang.write(dir, "report.json", live.out());
        Alang.Result replayed = Alang.run(EXAMPLES, "call", "orders.al", "quote", args, "--replay", recording.toString());
        assertEquals(live, replayed);

        // A call it does not hold gets no answer.
        Alang.Result other = Alang.run(EXAMPLES, "call", "orders.al", "quote", "{\"lines\": [{\"sku\": \"cake\", \"qty\": 1}]}",
            "--replay", recording.toString());
        assertEquals(1, other.code(), other::toString);
        assertEquals("R0015", ((Map<?, ?>) other.object().get("error")).get("code"), other::toString);
    }

    @Test
    void serveOverStdioAnswersEachMessageAndStopsWhenStdinEnds() {
        String session = String.join("\n",
            "{\"jsonrpc\": \"2.0\", \"id\": 1, \"method\": \"initialize\", \"params\": {\"protocolVersion\": \"2025-06-18\"}}",
            "{\"jsonrpc\": \"2.0\", \"method\": \"notifications/initialized\"}",
            "{\"jsonrpc\": \"2.0\", \"id\": 2, \"method\": \"tools/list\"}",
            "{\"jsonrpc\": \"2.0\", \"id\": 3, \"method\": \"tools/call\", \"params\": {\"name\": \"place_order\", \"arguments\": " + ORDER + "}}",
            "{\"jsonrpc\": \"2.0\", \"id\": 4, \"method\": \"tools/call\", \"params\": {\"name\": \"no_such_tool\", \"arguments\": {}}}") + "\n";
        Alang.Result r = Alang.runWithInput(EXAMPLES, session, "serve", "inventory.al");
        assertEquals(0, r.code(), r::toString);
        // stdout holds the protocol alone: one response per request, none for the notification. Calls run on
        // workers, so a response may overtake an earlier one; the ids pair them up.
        Map<Long, Map<?, ?>> byId = new TreeMap<>();
        r.out().lines().forEach(l -> {
            Map<?, ?> m = (Map<?, ?>) Json.parse(l);
            assertNull(byId.put(Alang.num(m.get("id")), m), r::toString);
        });
        assertEquals(Set.of(1L, 2L, 3L, 4L), byId.keySet(), r::toString);
        List<Map<?, ?>> responses = List.copyOf(byId.values());

        Map<?, ?> init = (Map<?, ?>) responses.get(0).get("result");
        assertEquals("alang", ((Map<?, ?>) init.get("serverInfo")).get("name"), r::toString);
        List<?> tools = (List<?>) ((Map<?, ?>) responses.get(1).get("result")).get("tools");
        assertTrue(tools.stream().anyMatch(t -> "place_order".equals(((Map<?, ?>) t).get("name"))), r::toString);
        Map<?, ?> call = (Map<?, ?>) responses.get(2).get("result");
        assertEquals(false, call.get("isError"), r::toString);
        assertEquals("{\"result\": {\"Accepted\": [7998]}}", Alang.text(call.get("structuredContent")), r::toString);
        assertNotNull(responses.get(3).get("error"), r::toString);

        assertTrue(r.err().contains("stdin ended; stopped"), r::toString);
    }

    @Test
    void serveOverHttpNeedsTheTokenAndStopsCleanly() throws Exception {
        String token = "integration-test-token-0123456789";
        Path tokenFile = Alang.write(dir, "token.txt", token + "\n");
        Process server = Alang.command(EXAMPLES, "serve", "inventory.al", "--http", "127.0.0.1:0", "--token-file", tokenFile.toString())
            .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        BlockingQueue<String> log = new LinkedBlockingQueue<>();
        StringBuilder all = new StringBuilder();
        Thread reader = Thread.ofVirtual().start(() -> {
            try (BufferedReader err = new BufferedReader(new InputStreamReader(server.getErrorStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = err.readLine()) != null; ) log.add(line);
            } catch (IOException e) {
                // The server ended.
            }
        });
        try {
            server.getOutputStream().close();
            Map<?, ?> listening = next(log, all, "listening");
            assertEquals(true, listening.get("auth"), all::toString);
            String base = "http://127.0.0.1:" + ((Number) listening.get("port")).intValue();

            try (HttpClient http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()) {
                assertEquals(200, get(http, base + "/health", null).statusCode());

                String init = "{\"jsonrpc\": \"2.0\", \"id\": 1, \"method\": \"initialize\", \"params\": {\"protocolVersion\": \"2025-06-18\"}}";
                assertEquals(401, post(http, base + "/mcp", null, null, init).statusCode(), "a request without the token");
                assertEquals(401, post(http, base + "/mcp", "wrong-token-0123456789abcdef", null, init).statusCode(), "a wrong token");

                HttpResponse<String> initialized = post(http, base + "/mcp", token, null, init);
                assertEquals(200, initialized.statusCode(), initialized::body);
                String session = initialized.headers().firstValue("Mcp-Session-Id").orElseThrow(() -> new AssertionError("no Mcp-Session-Id"));

                HttpResponse<String> called = post(http, base + "/mcp", token, session,
                    "{\"jsonrpc\": \"2.0\", \"id\": 2, \"method\": \"tools/call\", \"params\": {\"name\": \"place_order\", \"arguments\": " + ORDER + "}}");
                assertEquals(200, called.statusCode(), called::body);
                Map<?, ?> result = (Map<?, ?>) ((Map<?, ?>) Json.parse(called.body())).get("result");
                assertEquals(false, result.get("isError"), called::body);

                HttpResponse<String> metrics = get(http, base + "/metrics", token);
                assertEquals(200, metrics.statusCode());
                assertTrue(metrics.body().contains("alang_tool_calls_total{tool=\"place_order\",outcome=\"ok\"} 1"), metrics::body);
            }
            assertEquals("place_order", next(log, all, "call").get("tool"), all::toString);
        } finally {
            // Through the handle: Process.destroy() would also close the pipes, and the last lines of the log with them.
            server.toHandle().destroy();
            boolean ended = server.waitFor(Alang.COMMAND_SECONDS, TimeUnit.SECONDS);
            server.destroyForcibly();
            reader.join(Duration.ofSeconds(Alang.COMMAND_SECONDS));
            assertTrue(ended, "the server did not stop");
        }
        // destroy() is SIGTERM on Linux and macOS, on which the server lets calls finish and says so; on Windows it
        // ends the process at once.
        if (!System.getProperty("os.name").startsWith("Windows")) {
            assertEquals("stopped", next(log, all, "stopped").get("event"), all::toString);
        }
    }

    /** The next entry of the server's log whose event is {@code event}, waiting for it as long as a command may take. */
    private static Map<?, ?> next(BlockingQueue<String> log, StringBuilder all, String event) throws InterruptedException {
        while (true) {
            String line = log.poll(Alang.COMMAND_SECONDS, TimeUnit.SECONDS);
            assertNotNull(line, () -> "the server logged no " + event + " event:\n" + all);
            all.append(line).append('\n');
            Map<?, ?> entry = (Map<?, ?>) Json.parse(line);
            if (event.equals(entry.get("event"))) return entry;
        }
    }

    private static HttpResponse<String> get(HttpClient http, String url, String token) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(Alang.COMMAND_SECONDS));
        if (token != null) b.header("Authorization", "Bearer " + token);
        return http.send(b.GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> post(HttpClient http, String url, String token, String session, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(Alang.COMMAND_SECONDS))
            .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream");
        if (token != null) b.header("Authorization", "Bearer " + token);
        if (session != null) b.header("Mcp-Session-Id", session);
        return http.send(b.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }
}
