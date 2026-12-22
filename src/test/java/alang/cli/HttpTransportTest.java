package alang.cli;

import static org.junit.jupiter.api.Assertions.*;

import alang.check.Checker;
import alang.diag.Source;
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

/** `alang serve --http`: MCP's Streamable HTTP transport, with sessions, a token, logs and metrics. */
class HttpTransportTest {
    /**
     * The tag of a test that waits on a real clock: a keep-alive, a time limit, a deadline for slow clients,
     * a drain. Each takes seconds. Mutation testing leaves them out (pom.xml), as it would otherwise run them
     * for every mutant they reach that the faster tests let live, most of the interpreter among them.
     */
    static final String WAITS = "waits";

    private static final String PROGRAM = """
        /// Splits a bill evenly; the remainder goes to the first payers.
        tool fn split_bill(total_cents: i64, people: i64) -> list[i64; 4]
            requires people > 0 and people <= 4
        {
            var shares: list[i64; 4] = [];
            for i in 0..people {
                var share: i64 = total_cents / people;
                if i < total_cents % people {
                    share += 1;
                }
                push(mut shares, share);
            }
            return shares;
        }

        /// Adds up 0..n.
        tool fn spin(n: i64) -> i64 {
            var s: i64 = 0;
            for i in 0..n {
                s = wrapping_add(s, i);
            }
            return s;
        }
        """;

    private static final String TOKEN = "s3cret-token-0123456789";

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ByteArrayOutputStream log = new ByteArrayOutputStream();
    private HttpTransport transport;
    private Watchdog watchdog;
    private String base;

    private static McpServer server(long maxSteps, Watchdog watchdog, int workers, int queued) {
        Frontend.Result r = Frontend.compile(new Source("bill.al", PROGRAM), Checker.DEFAULT_MAX_STACK);
        assertTrue(r.ok(), () -> r.diags().renderText());
        return new McpServer(r.diags().source(), r.program(), maxSteps, watchdog, workers, queued);
    }

    @BeforeEach
    void start() throws IOException {
        watchdog = new Watchdog(0);
        transport = new HttpTransport(server(0, watchdog, 2, 4),
            new HttpTransport.Config("127.0.0.1", 0, TOKEN, List.of("https://app.example.com")),
            HttpTransport.jsonLog(new PrintStream(log, true, StandardCharsets.UTF_8)));
        base = "http://127.0.0.1:" + transport.start();
    }

    @AfterEach
    void stop() {
        transport.stop();
        watchdog.close();
    }

    private HttpResponse<String> send(String method, String path, String body, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(30))
            .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        for (int i = 0; i < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String session, String body) throws Exception {
        List<String> h = new ArrayList<>(List.of("Authorization", "Bearer " + TOKEN, "Content-Type", "application/json",
            "Accept", "application/json, text/event-stream"));
        if (session != null) h.addAll(List.of("Mcp-Session-Id", session));
        return send("POST", "/mcp", body, h.toArray(String[]::new));
    }

    private String initialize() throws Exception {
        HttpResponse<String> r = post(null, "{\"jsonrpc\": \"2.0\", \"id\": 1, \"method\": \"initialize\", \"params\": "
            + "{\"protocolVersion\": \"2025-06-18\", \"capabilities\": {}, \"clientInfo\": {\"name\": \"t\", \"version\": \"1\"}}}");
        assertEquals(200, r.statusCode(), r.body());
        Map<?, ?> result = (Map<?, ?>) ((Map<?, ?>) Json.parse(r.body())).get("result");
        assertEquals("2025-06-18", result.get("protocolVersion"));
        assertEquals(false, ((Map<?, ?>) ((Map<?, ?>) result.get("capabilities")).get("tools")).get("listChanged"));
        String session = r.headers().firstValue("Mcp-Session-Id").orElseThrow();
        assertEquals(32, session.length());
        assertEquals(202, post(session, "{\"jsonrpc\": \"2.0\", \"method\": \"notifications/initialized\"}").statusCode());
        return session;
    }

    private static String call(int id, String tool, String args) {
        return "{\"jsonrpc\": \"2.0\", \"id\": " + id + ", \"method\": \"tools/call\", \"params\": {\"name\": \"" + tool
            + "\", \"arguments\": " + args + "}}";
    }

    @Test
    void servesASession() throws Exception {
        String session = initialize();
        HttpResponse<String> list = post(session, "{\"jsonrpc\": \"2.0\", \"id\": 2, \"method\": \"tools/list\"}");
        assertEquals(200, list.statusCode());
        assertTrue(list.headers().firstValue("Content-Type").orElseThrow().startsWith("application/json"));
        List<?> tools = (List<?>) ((Map<?, ?>) ((Map<?, ?>) Json.parse(list.body())).get("result")).get("tools");
        assertEquals(2, tools.size());

        HttpResponse<String> r = post(session, call(3, "split_bill", "{\"total_cents\": 1000, \"people\": 3}"));
        assertEquals(200, r.statusCode(), r.body());
        Map<?, ?> result = (Map<?, ?>) ((Map<?, ?>) Json.parse(r.body())).get("result");
        assertEquals(false, result.get("isError"));
        assertEquals(List.of(334, 333, 333), ((List<?>) ((Map<?, ?>) result.get("structuredContent")).get("result"))
            .stream().map(n -> ((Number) n).intValue()).toList());

        assertEquals(204, send("DELETE", "/mcp", null, "Authorization", "Bearer " + TOKEN, "Mcp-Session-Id", session).statusCode());
        assertEquals(404, post(session, "{\"jsonrpc\": \"2.0\", \"id\": 4, \"method\": \"ping\"}").statusCode());
    }

    @Test
    void keepsTheIdsOfTwoSessionsApart() throws Exception {
        String a = initialize();
        String b = initialize();
        assertTrue(!a.equals(b));
        CompletableFuture<HttpResponse<String>> slow = CompletableFuture.supplyAsync(() -> {
            try {
                return post(a, call(7, "spin", "{\"n\": 1000000000000000}"));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        // The same id in another session is a call of its own, not one "in use".
        HttpResponse<String> r = post(b, call(7, "split_bill", "{\"total_cents\": 10, \"people\": 2}"));
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.body().contains("\"isError\": false"), r.body());
        // Cancel session a's call: its request is answered with a cancellation error.
        awaitInFlight(1);
        assertEquals(202, post(a, "{\"jsonrpc\": \"2.0\", \"method\": \"notifications/cancelled\", \"params\": {\"requestId\": 7}}")
            .statusCode());
        HttpResponse<String> cancelled = slow.get(30, TimeUnit.SECONDS);
        assertEquals(200, cancelled.statusCode());
        Map<?, ?> error = (Map<?, ?>) ((Map<?, ?>) Json.parse(cancelled.body())).get("error");
        assertEquals(McpServer.REQUEST_CANCELLED, ((Number) error.get("code")).intValue());
    }

    /** Waits, up to about 30 s, until the metrics show {@code n} calls in flight. */
    private void awaitInFlight(int n) throws Exception {
        for (int i = 0; i < 30_000; i++) {
            if (transport.metrics().contains("alang_tool_calls_in_flight " + n + "\n")) return;
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000);
        }
        throw new AssertionError("never " + n + " calls in flight:\n" + transport.metrics());
    }

    @Test
    void refusesRequestsWithoutTheToken() throws Exception {
        HttpResponse<String> r = send("POST", "/mcp", "{}");
        assertEquals(401, r.statusCode());
        assertEquals("Bearer", r.headers().firstValue("WWW-Authenticate").orElseThrow());
        assertEquals(401, send("POST", "/mcp", "{}", "Authorization", "Bearer wrong").statusCode());
        assertEquals(401, send("GET", "/metrics", null).statusCode());
        // The health check needs none, but tells a stranger nothing else: not the version, whose flaws could be looked up.
        HttpResponse<String> health = send("GET", "/health", null);
        assertEquals(200, health.statusCode());
        assertEquals(Map.of("status", "ok"), Json.parse(health.body()));
        // A wrong token is refused, as on every other path, so that guessing it here is counted as a 401.
        HttpResponse<String> guessed = send("GET", "/health", null, "Authorization", "Bearer wrong");
        assertEquals(401, guessed.statusCode());
        assertEquals("Bearer", guessed.headers().firstValue("WWW-Authenticate").orElseThrow());
        Map<?, ?> known = (Map<?, ?>) Json.parse(send("GET", "/health", null, "Authorization", "Bearer " + TOKEN).body());
        assertEquals(Main.VERSION, known.get("version"));
        assertEquals(Map.of("status", "ok"), Json.parse(send("GET", "/health", null, "Authorization", "Bearer " + TOKEN,
            "Origin", "https://evil.example").body()));
    }

    /** No response is sniffed as a page, run, framed or cached: an error that quotes the Origin sent included. */
    @Test
    void hardensEveryResponse() throws Exception {
        String session = initialize();
        List<HttpResponse<String>> responses = List.of(
            send("GET", "/health", null),
            send("POST", "/mcp", "{}"),
            send("POST", "/mcp", "{}", "Authorization", "Bearer " + TOKEN, "Origin", "https://<script>alert(1)</script>"),
            send("GET", "/metrics", null, "Authorization", "Bearer " + TOKEN),
            post(session, call(2, "split_bill", "{\"total_cents\": 100, \"people\": 3}")),
            post(session, "{\"jsonrpc\": \"2.0\", \"method\": \"notifications/initialized\"}"),
            send("DELETE", "/mcp", null, "Authorization", "Bearer " + TOKEN, "Mcp-Session-Id", session));
        for (HttpResponse<String> r : responses) {
            assertHardened(r.headers(), r.request().method() + " " + r.request().uri().getPath() + " " + r.statusCode());
        }
    }

    private static void assertHardened(java.net.http.HttpHeaders headers, String what) {
        assertEquals("nosniff", headers.firstValue("X-Content-Type-Options").orElse(null), what);
        assertEquals("no-store", headers.firstValue("Cache-Control").orElse(null), what);
        assertEquals("default-src 'none'; frame-ancestors 'none'", headers.firstValue("Content-Security-Policy").orElse(null), what);
    }

    @Test
    void checksSessionsOriginsAndMethods() throws Exception {
        assertEquals(400, post(null, "{\"jsonrpc\": \"2.0\", \"id\": 1, \"method\": \"ping\"}").statusCode());
        assertEquals(404, post("feed", "{\"jsonrpc\": \"2.0\", \"id\": 1, \"method\": \"ping\"}").statusCode());
        String auth = "Bearer " + TOKEN;
        assertEquals(403, send("POST", "/mcp", "{}", "Authorization", auth, "Origin", "https://evil.example").statusCode());
        assertEquals(400, send("POST", "/mcp", "{}", "Authorization", auth, "Origin", "https://app.example.com").statusCode());
        assertEquals(400, send("POST", "/mcp", "{}", "Authorization", auth, "Origin", "http://localhost:3000").statusCode());
        HttpResponse<String> get = send("GET", "/mcp", null, "Authorization", auth);
        assertEquals(405, get.statusCode());
        assertEquals(404, send("GET", "/other", null, "Authorization", auth).statusCode());
        assertEquals(400, send("POST", "/mcp", "{}", "Authorization", auth, "MCP-Protocol-Version", "1999-01-01").statusCode());
        String session = initialize();
        HttpResponse<String> junk = post(session, "not json");
        assertEquals(200, junk.statusCode());
        assertTrue(junk.body().contains("-32700"), junk.body());
        for (String nothing : List.of("", " \n")) {
            HttpResponse<String> empty = post(session, nothing);
            assertEquals(200, empty.statusCode());
            assertTrue(empty.body().contains("-32700") && empty.body().contains("the message is empty"), empty.body());
        }
        HttpResponse<String> big = post(session, "[" + "1,".repeat(HttpTransport.MAX_BODY / 2) + "1]");
        assertEquals(413, big.statusCode());
    }

    /**
     * The log entries of the requests to {@code path}, in order, once there are {@code n}: a request is logged
     * after it is answered, so the last one's entry can come a moment after its response (waits about 30 s at most).
     */
    private List<Map<?, ?>> requestsTo(String path, int n) {
        List<Map<?, ?>> found = new ArrayList<>();
        for (int i = 0; i < 30_000; i++) {
            found.clear();
            for (String line : log.toString(StandardCharsets.UTF_8).split("\n")) {
                Map<?, ?> e = (Map<?, ?>) Json.parse(line);
                if ("request".equals(e.get("event")) && path.equals(e.get("path"))) found.add(e);
            }
            if (found.size() >= n) return found;
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000);
        }
        throw new AssertionError("never " + n + " requests to " + path + " logged:\n" + log.toString(StandardCharsets.UTF_8));
    }

    /** A refused request's log entry says why, as the client was told, and who sent it; a 401 whether a token came. */
    @Test
    void logsWhyARequestWasRefused() throws Exception {
        // Each is logged after its answer, by a thread of its own: wait for its entry before sending the next, or
        // the two entries can swap places.
        send("POST", "/mcp", "{}");
        requestsTo("/mcp", 1);
        send("POST", "/mcp", "{}", "Authorization", "Bearer wrong");
        requestsTo("/mcp", 2);
        post(null, "{\"jsonrpc\": \"2.0\", \"id\": 1, \"method\": \"ping\"}");
        requestsTo("/mcp", 3);
        send("GET", "/mcp", null, "Authorization", "Bearer " + TOKEN);
        requestsTo("/mcp", 4);
        String session = initialize();
        post(session, "{\"jsonrpc\": \"2.0\", \"id\": 2, \"method\": \"no/such\"}");
        requestsTo("/mcp", 7);
        post(session, "{\"jsonrpc\": \"2.0\", \"id\": 3, \"method\": \"tools/call\", \"params\": {\"name\": \"" + "x".repeat(500)
            + "\", \"arguments\": {}}}");

        // 4 refused, 2 to start the session, 2 more.
        List<Map<?, ?>> mcp = requestsTo("/mcp", 8);
        Map<?, ?> none = mcp.get(0);
        assertEquals(401, ((Number) none.get("status")).intValue());
        assertEquals("missing", none.get("token"));
        assertEquals("a valid Authorization: Bearer token is required", none.get("reason"));
        assertEquals("127.0.0.1", none.get("client"));
        assertEquals("wrong", mcp.get(1).get("token"));
        assertEquals("the Mcp-Session-Id header is missing: send initialize first", mcp.get(2).get("reason"));
        assertNull(mcp.get(2).get("token"));
        assertEquals("method not allowed; allowed: POST, DELETE", mcp.get(3).get("reason"));
        // A request served is not refused: no reason.
        Map<?, ?> initialized = mcp.stream().filter(e -> "initialize".equals(e.get("rpc"))).findFirst().orElseThrow();
        assertNull(initialized.get("reason"));
        assertNull(initialized.get("rpc_error"));
        // A JSON-RPC error is logged with its code, though its status is 200.
        Map<?, ?> unknown = mcp.stream().filter(e -> "no/such".equals(e.get("rpc"))).findFirst().orElseThrow();
        assertEquals(200, ((Number) unknown.get("status")).intValue());
        assertEquals(McpServer.METHOD_NOT_FOUND, ((Number) unknown.get("rpc_error")).intValue());
        assertTrue(unknown.get("reason") instanceof String r && !r.isEmpty(), unknown.toString());
        // A reason that quotes what a caller sent is cut short.
        Map<?, ?> longName = mcp.get(mcp.size() - 1);
        assertEquals(McpServer.INVALID_PARAMS, ((Number) longName.get("rpc_error")).intValue(), longName.toString());
        assertEquals(HttpTransport.MAX_LOGGED_REASON, ((String) longName.get("reason")).length(), longName.toString());
    }

    /** A session ended to make room for a new one is logged, so that its client's 404 can be explained. */
    @Test
    void logsASessionEndedToMakeRoom() throws Exception {
        String first = initialize();
        for (int i = 1; i < HttpTransport.MAX_SESSIONS; i++) initialize();
        assertTrue(log.toString(StandardCharsets.UTF_8).lines().noneMatch(l -> l.contains("\"session_ended\"")));
        initialize();
        List<Map<?, ?>> ended = log.toString(StandardCharsets.UTF_8).lines().<Map<?, ?>>map(l -> (Map<?, ?>) Json.parse(l))
            .filter(e -> "session_ended".equals(e.get("event"))).toList();
        assertEquals(1, ended.size(), ended.toString());
        assertEquals(first, ended.get(0).get("session"));
        assertEquals("evicted", ended.get(0).get("reason"));
        assertEquals(404, post(first, "{\"jsonrpc\": \"2.0\", \"id\": 9, \"method\": \"ping\"}").statusCode());
    }

    @Test
    void logsAndCounts() throws Exception {
        String session = initialize();
        post(session, call(2, "split_bill", "{\"total_cents\": 1000, \"people\": 3}"));
        post(session, call(3, "split_bill", "{\"total_cents\": 1000, \"people\": 0}"));
        post(session, call(4, "split_bill", "{\"total_cents\": \"x\", \"people\": 0}"));
        String metrics = send("GET", "/metrics", null, "Authorization", "Bearer " + TOKEN).body();
        assertTrue(metrics.contains("alang_tool_calls_total{tool=\"split_bill\",outcome=\"ok\"} 1\n"), metrics);
        assertTrue(metrics.contains("alang_tool_calls_total{tool=\"split_bill\",outcome=\"R0006\"} 1\n"), metrics);
        assertTrue(metrics.contains("alang_tool_calls_total{tool=\"split_bill\",outcome=\"bad_arguments\"} 1\n"), metrics);
        assertTrue(metrics.contains("alang_tool_call_steps_total{tool=\"split_bill\"} 16\n"), metrics);
        assertTrue(metrics.contains("alang_sessions 1\n"), metrics);
        assertTrue(metrics.contains("# TYPE alang_http_requests_total counter\n"), metrics);

        List<Map<?, ?>> events = new ArrayList<>();
        for (String line : log.toString(StandardCharsets.UTF_8).split("\n")) events.add((Map<?, ?>) Json.parse(line));
        assertEquals("listening", events.get(0).get("event"));
        assertEquals(Main.VERSION, events.get(0).get("version"));
        List<Map<?, ?>> callEvents = events.stream().filter(e -> "call".equals(e.get("event"))).toList();
        Map<?, ?> callEvent = callEvents.get(0);
        assertEquals("split_bill", callEvent.get("tool"));
        assertEquals("ok", callEvent.get("outcome"));
        assertEquals(2, ((Number) callEvent.get("id")).intValue());
        assertNotNull(callEvent.get("time"));
        assertNull(callEvent.get("message"));
        // A trap says what and where, for the operator; arguments that do not decode say why.
        Map<?, ?> trap = callEvents.get(1);
        assertEquals("R0006", trap.get("outcome"));
        assertTrue(trap.get("message") instanceof String m && !m.isEmpty(), trap.toString());
        assertTrue(trap.get("line") instanceof Number, trap.toString());
        assertEquals("bad_arguments", callEvents.get(2).get("outcome"));
        assertTrue(callEvents.get(2).get("message") instanceof String, callEvents.get(2).toString());
        Map<?, ?> request = events.stream().filter(e -> "tools/call".equals(e.get("rpc"))).findFirst().orElseThrow();
        assertEquals(session, request.get("session"));
        assertEquals(200, ((Number) request.get("status")).intValue());
        // The request and its call have the same id, so the one can be found from the other.
        assertEquals(2, ((Number) request.get("id")).intValue());
    }

    @Test
    void needsATokenToListenBeyondThisMachine() {
        McpServer s = server(0, watchdog, 1, 1);
        ServeLog sink = HttpTransport.jsonLog(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
        assertThrows(IllegalArgumentException.class,
            () -> new HttpTransport(s, new HttpTransport.Config("0.0.0.0", 0, null, List.of()), sink));
        assertTrue(HttpTransport.isLoopback("localhost"));
        assertTrue(HttpTransport.isLoopback("::1"));
    }

    /** Without a token every local process can call the tools: the listening line says so, and how to change it. */
    @Test
    void warnsWithoutAToken() throws Exception {
        ByteArrayOutputStream open = new ByteArrayOutputStream();
        HttpTransport t = new HttpTransport(server(0, watchdog, 1, 1), new HttpTransport.Config("127.0.0.1", 0, null, List.of()),
            HttpTransport.jsonLog(new PrintStream(open, true, StandardCharsets.UTF_8)));
        t.start();
        t.stop();
        Map<?, ?> listening = (Map<?, ?>) Json.parse(open.toString(StandardCharsets.UTF_8).lines().findFirst().orElseThrow());
        assertEquals(false, listening.get("auth"));
        assertTrue(((String) listening.get("warning")).contains("every process and user on this machine can call the tools"),
            listening.toString());
        assertNull(((Map<?, ?>) Json.parse(log.toString(StandardCharsets.UTF_8).lines().findFirst().orElseThrow())).get("warning"));
    }

    /** Sends {@code request} as it is, on a connection of its own, and returns the status line of the answer. */
    private static String raw(int port, String request) throws IOException {
        try (java.net.Socket socket = new java.net.Socket("127.0.0.1", port)) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8)).readLine();
        }
    }

    /**
     * Without a token, a web page whose name an attacker points at 127.0.0.1 (DNS rebinding) must not reach the
     * tools or the metrics: its requests name its own host, and a GET of it carries no Origin.
     */
    @Test
    void refusesOtherHostsWithoutAToken() throws Exception {
        HttpTransport t = new HttpTransport(server(0, watchdog, 1, 1), new HttpTransport.Config("127.0.0.1", 0, null, List.of()),
            HttpTransport.jsonLog(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)));
        int port = t.start();
        try {
            String init = "{\"jsonrpc\": \"2.0\", \"id\": 1, \"method\": \"initialize\", \"params\": {\"protocolVersion\": "
                + "\"2025-06-18\", \"capabilities\": {}, \"clientInfo\": {\"name\": \"t\", \"version\": \"1\"}}}";
            for (String host : List.of("attacker.example:" + port, "attacker.example", "localhost.attacker.example",
                    "10.0.0.1:" + port, "[::2]:" + port, "127.0.0.1.nip.io", "0x7f.0.0.1")) {
                assertEquals("HTTP/1.1 403 Forbidden", raw(port, "GET /metrics HTTP/1.1\r\nHost: " + host + "\r\n\r\n"), host);
                assertEquals("HTTP/1.1 403 Forbidden", raw(port, "POST /mcp HTTP/1.1\r\nHost: " + host + "\r\nContent-Type: "
                    + "application/json\r\nContent-Length: " + init.length() + "\r\n\r\n" + init), host);
            }
            for (String host : List.of("127.0.0.1:" + port, "localhost:" + port, "LocalHost", "127.1.2.3", "[::1]:" + port,
                    "app.localhost:" + port)) {
                assertEquals("HTTP/1.1 200 OK", raw(port, "GET /metrics HTTP/1.1\r\nHost: " + host + "\r\n\r\n"), host);
            }
            // A load balancer's health check goes through whatever it calls the server.
            assertEquals("HTTP/1.1 200 OK", raw(port, "GET /health HTTP/1.1\r\nHost: attacker.example\r\n\r\n"));
        } finally {
            t.stop();
        }
        // With a token, a page cannot authenticate whatever its name, so any Host is served.
        assertEquals("HTTP/1.1 200 OK", raw(URI.create(base).getPort(), "GET /metrics HTTP/1.1\r\nHost: mcp.example.com\r\n"
            + "Authorization: Bearer " + TOKEN + "\r\n\r\n"));
    }

    @Test
    void readsTheNameInAHostHeader() {
        assertEquals("localhost", HttpTransport.hostName("LocalHost:8080"));
        assertEquals("[::1]", HttpTransport.hostName("[::1]:8080"));
        assertEquals("[::1]", HttpTransport.hostName("[::1]"));
        assertEquals("127.0.0.1", HttpTransport.hostName(" 127.0.0.1 "));
        assertTrue(HttpTransport.isLoopbackName("localhost."));
        assertTrue(HttpTransport.isLoopbackName("127.255.255.254"));
        assertTrue(HttpTransport.isLoopbackName("[::ffff:127.0.0.1]"));
        assertFalse(HttpTransport.isLoopbackName("127.0.0.256"));
        assertFalse(HttpTransport.isLoopbackName("1270.0.0.1"));
        assertFalse(HttpTransport.isLoopbackName("[::]"));
        assertFalse(HttpTransport.isLoopbackName("[::1"));
        assertFalse(HttpTransport.isLoopbackName("localhost.example"));
        assertFalse(HttpTransport.isLoopbackName(""));
    }

    /**
     * A client that never finishes its request (slowloris) is cut off once its time to send it is up, before the
     * token is checked; the tests' JVM sets that time to a few seconds (pom.xml), and by default it is 30.
     */
    @Test
    @Tag(WAITS)
    void cutsOffAClientThatSendsTooSlowly() throws Exception {
        long seconds = HttpTransport.requestDeadlineSeconds();
        assertTrue(seconds > 0 && seconds <= 30, "the deadline is " + seconds + " s");
        try (java.net.Socket socket = new java.net.Socket("127.0.0.1", URI.create(base).getPort())) {
            socket.setSoTimeout((int) (seconds + 10) * 1000);
            socket.getOutputStream().write("POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\n".getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            // The server closes the connection; a SocketTimeoutException here means it held it open.
            assertEquals(-1, socket.getInputStream().read());
        }
    }

    @Test
    void refusesCallsWhenTheQueueIsFull() throws Exception {
        McpServer s = server(0, watchdog, 1, 1);
        s.start();
        try {
            McpServer.Session session = s.newSession(null);
            List<CompletableFuture<Map<String, Object>>> answers = new ArrayList<>();
            List<Map<String, Object>> immediate = new ArrayList<>();
            for (int id = 1; id <= 3; id++) {
                CompletableFuture<Map<String, Object>> f = new CompletableFuture<>();
                answers.add(f);
                immediate.add(s.handle(session, call(id, "spin", "{\"n\": 1000000000000000}").getBytes(StandardCharsets.UTF_8),
                    f::complete));
            }
            assertTrue(immediate.get(0) == McpServer.PENDING);
            assertTrue(immediate.get(1) == McpServer.PENDING);
            Map<?, ?> busy = (Map<?, ?>) immediate.get(2).get("error");
            assertEquals(McpServer.SERVER_BUSY, ((Number) busy.get("code")).intValue());
            s.endSession(session, "test over");
            for (int i = 0; i < 2; i++) assertEquals(null, answers.get(i).get(30, TimeUnit.SECONDS));
        } finally {
            s.stop();
        }
    }

    @Test
    void cliRefusesBadHttpOptions(@TempDir Path dir) throws IOException {
        Path prog = dir.resolve("bill.al");
        Files.writeString(prog, PROGRAM);
        Path shortToken = dir.resolve("short");
        Files.writeString(shortToken, "abc\n");
        assertEquals(2, cli("serve", prog.toString(), "--http", "x:y"));
        assertEquals(2, cli("serve", prog.toString(), "--http", "70000"));
        assertEquals(2, cli("serve", prog.toString(), "--token-file", shortToken.toString()));
        assertEquals(2, cli("serve", prog.toString(), "--http", "0", "--token-file", shortToken.toString()));
        assertEquals(2, cli("serve", prog.toString(), "--http", "0.0.0.0:0"));
        assertEquals(2, cli("serve", prog.toString(), "--workers", "0"));
    }

    // ---------------------------------------------------------------- the modern revision (2026-07-28)

    /** A modern request; {@code params} without braces, the _meta added. */
    private static String modern(Object id, String method, String params, String capabilities) {
        return "{\"jsonrpc\": \"2.0\", \"id\": " + id + ", \"method\": \"" + method + "\", \"params\": {"
            + (params.isEmpty() ? "" : params + ", ") + "\"_meta\": {\"io.modelcontextprotocol/protocolVersion\": \"2026-07-28\", "
            + "\"io.modelcontextprotocol/clientCapabilities\": " + capabilities + "}}}";
    }

    private static String modern(Object id, String method, String params) {
        return modern(id, method, params, "{}");
    }

    /** POSTs {@code body} with the token and {@code headers}. */
    private HttpResponse<String> postWith(String body, String... headers) throws Exception {
        List<String> h = new ArrayList<>(List.of("Authorization", "Bearer " + TOKEN, "Content-Type", "application/json",
            "Accept", "application/json, text/event-stream"));
        h.addAll(List.of(headers));
        return send("POST", "/mcp", body, h.toArray(String[]::new));
    }

    /** POSTs modern request {@code body} with the headers that mirror it: the revision, the method and, if given, the name. */
    private HttpResponse<String> postModern(String body, String method, String name) throws Exception {
        return name == null ? postWith(body, "MCP-Protocol-Version", "2026-07-28", "Mcp-Method", method)
            : postWith(body, "MCP-Protocol-Version", "2026-07-28", "Mcp-Method", method, "Mcp-Name", name);
    }

    /** The JSON-RPC message of a response: its body, or the last event of an event stream. */
    private static Map<?, ?> answerOf(HttpResponse<String> r) {
        String body = r.body();
        if (r.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream")) {
            List<String> data = body.lines().filter(l -> l.startsWith("data: ")).toList();
            assertFalse(data.isEmpty(), body);
            body = data.get(data.size() - 1).substring(6);
        }
        return (Map<?, ?>) Json.parse(body);
    }

    private static int errorCode(HttpResponse<String> r) {
        Map<?, ?> error = (Map<?, ?>) answerOf(r).get("error");
        assertNotNull(error, r.body());
        return ((Number) error.get("code")).intValue();
    }

    /** A modern request needs no session: none is made, and one it names is not looked at. */
    @Test
    void servesModernRequestsWithoutASession() throws Exception {
        HttpResponse<String> discover = postModern(modern(1, "server/discover", ""), "server/discover", null);
        assertEquals(200, discover.statusCode(), discover.body());
        Map<?, ?> result = (Map<?, ?>) answerOf(discover).get("result");
        assertEquals(McpServer.PROTOCOL_VERSIONS, result.get("supportedVersions"));
        assertEquals("complete", result.get("resultType"));
        assertTrue(discover.headers().firstValue("Mcp-Session-Id").isEmpty());

        String call = modern(2, "tools/call", "\"name\": \"split_bill\", \"arguments\": {\"total_cents\": 1000, \"people\": 3}");
        HttpResponse<String> r = postModern(call, "tools/call", "split_bill");
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.headers().firstValue("Content-Type").orElseThrow().startsWith("application/json"));
        Map<?, ?> called = (Map<?, ?>) answerOf(r).get("result");
        assertEquals(List.of(334, 333, 333), ((List<?>) ((Map<?, ?>) called.get("structuredContent")).get("result"))
            .stream().map(n -> ((Number) n).intValue()).toList());
        assertEquals("alang", ((Map<?, ?>) ((Map<?, ?>) called.get("_meta")).get(McpServer.SERVER_INFO)).get("name"));
        // A name written in Base64, and a session id from an older revision, which is ignored.
        String encoded = "=?base64?" + Base64.getEncoder().encodeToString("split_bill".getBytes(StandardCharsets.UTF_8)) + "?=";
        HttpResponse<String> again = postWith(call, "MCP-Protocol-Version", "2026-07-28", "Mcp-Method", "tools/call",
            "Mcp-Name", encoded, "Mcp-Session-Id", "feed");
        assertEquals(200, again.statusCode(), again.body());
        assertTrue(again.headers().firstValue("Mcp-Session-Id").isEmpty());
        assertTrue(transport.metrics().contains("alang_sessions 0\n"), transport.metrics());
    }

    /**
     * The headers must mirror the body (400, -32020); the revision must be one the server speaks (400, -32022,
     * with the ones it does) and the _meta whole (400, -32602); an unknown method is 404.
     */
    @Test
    void checksModernRequests() throws Exception {
        String call = modern(1, "tools/call", "\"name\": \"split_bill\", \"arguments\": {\"total_cents\": 10, \"people\": 2}");
        HttpResponse<String> r = postWith(call, "Mcp-Method", "tools/call", "Mcp-Name", "split_bill");
        assertEquals(400, r.statusCode());
        assertEquals(McpServer.HEADER_MISMATCH, errorCode(r));
        assertTrue(r.body().contains("MCP-Protocol-Version header is missing"), r.body());
        r = postModern(call, "tools/list", "split_bill");
        assertEquals(400, r.statusCode());
        assertTrue(r.body().contains("Mcp-Method header value 'tools/list' does not match body value 'tools/call'"), r.body());
        r = postModern(call, "tools/call", null);
        assertEquals(McpServer.HEADER_MISMATCH, errorCode(r));
        r = postModern(call, "tools/call", "spin");
        assertEquals(400, r.statusCode());
        assertTrue(r.body().contains("Mcp-Name header value 'spin' does not match body value 'split_bill'"), r.body());
        r = postModern(call.replace("2026-07-28", "2025-11-25"), "tools/call", "split_bill");
        assertEquals(McpServer.HEADER_MISMATCH, errorCode(r));

        r = postWith(call, "MCP-Protocol-Version", "2099-01-01", "Mcp-Method", "tools/call", "Mcp-Name", "split_bill");
        assertEquals(400, r.statusCode());
        Map<?, ?> unsupported = (Map<?, ?>) answerOf(r).get("error");
        assertEquals(McpServer.UNSUPPORTED_PROTOCOL_VERSION, ((Number) unsupported.get("code")).intValue());
        assertEquals(1, ((Number) answerOf(r).get("id")).intValue());
        assertEquals(Map.of("supported", McpServer.PROTOCOL_VERSIONS, "requested", "2099-01-01"), unsupported.get("data"));
        r = postWith(call.replace("2026-07-28", "2099-01-01"), "MCP-Protocol-Version", "2099-01-01", "Mcp-Method", "tools/call",
            "Mcp-Name", "split_bill");
        assertEquals(McpServer.UNSUPPORTED_PROTOCOL_VERSION, errorCode(r));

        // A body that is not one JSON object is a JSON-RPC error, not a crash of the server.
        r = postModern("not json", "tools/list", null);
        assertEquals(400, r.statusCode());
        assertEquals(McpServer.PARSE_ERROR, errorCode(r));
        r = postModern("[1, 2]", "tools/list", null);
        assertEquals(400, r.statusCode());
        assertEquals(McpServer.INVALID_REQUEST, errorCode(r));

        r = postModern(modern(2, "tools/list", "", "null"), "tools/list", null);
        assertEquals(400, r.statusCode());
        assertEquals(McpServer.INVALID_PARAMS, errorCode(r));
        r = postModern("{\"jsonrpc\": \"2.0\", \"id\": 3, \"method\": \"tools/list\"}", "tools/list", null);
        assertEquals(400, r.statusCode());
        assertEquals(McpServer.INVALID_PARAMS, errorCode(r));
        r = postModern(modern(4, "prompts/list", ""), "prompts/list", null);
        assertEquals(404, r.statusCode());
        assertEquals(McpServer.METHOD_NOT_FOUND, errorCode(r));
        r = postModern(modern(5, "ping", ""), "ping", null);
        assertEquals(404, r.statusCode());
        // A failing call is a result, as before.
        r = postModern(modern(6, "tools/call", "\"name\": \"nope\""), "tools/call", "nope");
        assertEquals(200, r.statusCode());
        assertEquals(McpServer.INVALID_PARAMS, errorCode(r));
    }

    /**
     * A modern call still running after a second is answered as an event stream, kept alive with comments; a
     * client that closes it cancels the call.
     */
    @Test
    @Tag(WAITS)
    void closingTheStreamOfAModernCallCancelsIt() throws Exception {
        String body = modern(7, "tools/call", "\"name\": \"spin\", \"arguments\": {\"n\": 1000000000000000}");
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        try (java.net.Socket socket = new java.net.Socket("127.0.0.1", URI.create(base).getPort())) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            out.write(("POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer " + TOKEN + "\r\n"
                + "Content-Type: application/json\r\nAccept: application/json, text/event-stream\r\n"
                + "MCP-Protocol-Version: 2026-07-28\r\nMcp-Method: tools/call\r\nMcp-Name: spin\r\n"
                + "Content-Length: " + bytes.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(bytes);
            out.flush();
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            List<String> head = new ArrayList<>();
            for (String line = in.readLine(); line != null && !line.isEmpty(); line = in.readLine()) head.add(line);
            assertEquals("HTTP/1.1 200 OK", head.get(0));
            assertTrue(head.stream().anyMatch(l -> l.equalsIgnoreCase("Content-Type: text/event-stream")), head.toString());
            // The first chunk: its size, then a comment.
            in.readLine();
            assertEquals(":", in.readLine());
        }
        awaitInFlight(0);
        assertTrue(transport.metrics().contains("alang_tool_calls_total{tool=\"spin\",outcome=\"cancelled\"} 1\n"),
            transport.metrics());
        // The stream the client closed holds nothing up: stopping does not wait out its 5 s for requests in progress.
        CompletableFuture.runAsync(transport::stop).get(2, TimeUnit.SECONDS);
    }

    /** Stopping waits for the requests in progress, and answers 503 to any that comes meanwhile. */
    @Test
    @Tag(WAITS)
    void stoppingFinishesTheRequestsInProgressAndRefusesNewOnes() throws Exception {
        Watchdog limit = new Watchdog(1500);
        HttpTransport t = new HttpTransport(server(0, limit, 1, 1), new HttpTransport.Config("127.0.0.1", 0, TOKEN, List.of()),
            HttpTransport.jsonLog(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)));
        String saved = base;
        try {
            base = "http://127.0.0.1:" + t.start();
            CompletableFuture<HttpResponse<String>> running = CompletableFuture.supplyAsync(() -> {
                try {
                    return postModern(modern(9, "tools/call", "\"name\": \"spin\", \"arguments\": {\"n\": 1000000000000000}"),
                        "tools/call", "spin");
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            for (int i = 0; !t.metrics().contains("alang_tool_calls_in_flight 1\n"); i++) {
                assertTrue(i < 30_000, t.metrics());
                java.util.concurrent.locks.LockSupport.parkNanos(1_000_000);
            }
            CompletableFuture<Void> stopping = CompletableFuture.runAsync(t::stop);
            int status = 200;
            for (int i = 0; status == 200; i++) {
                assertTrue(i < 3000, "never refused while stopping");
                status = send("GET", "/health", null).statusCode();
                java.util.concurrent.locks.LockSupport.parkNanos(1_000_000);
            }
            assertEquals(503, status);
            // It waits for the call, which its time limit stops, and not for the rest of the 5 s it allows.
            stopping.get(4, TimeUnit.SECONDS);
            HttpResponse<String> r = running.get(30, TimeUnit.SECONDS);
            assertEquals(200, r.statusCode());
            assertEquals(true, ((Map<?, ?>) answerOf(r).get("result")).get("isError"));
        } finally {
            base = saved;
            t.stop();
            limit.close();
        }
    }

    /** A stream ends with the call's answer, here the error result of one stopped at its time limit. */
    @Test
    @Tag(WAITS)
    void aStreamedCallEndsWithItsAnswer() throws Exception {
        Watchdog limit = new Watchdog(1500);
        HttpTransport t = new HttpTransport(server(0, limit, 1, 1), new HttpTransport.Config("127.0.0.1", 0, TOKEN, List.of()),
            HttpTransport.jsonLog(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)));
        String saved = base;
        try {
            base = "http://127.0.0.1:" + t.start();
            HttpResponse<String> r = postModern(modern(8, "tools/call", "\"name\": \"spin\", \"arguments\": {\"n\": 1000000000000000}"),
                "tools/call", "spin");
            assertEquals(200, r.statusCode());
            assertEquals("text/event-stream", r.headers().firstValue("Content-Type").orElseThrow());
            Map<?, ?> answer = answerOf(r);
            assertEquals(8, ((Number) answer.get("id")).intValue());
            assertEquals(true, ((Map<?, ?>) answer.get("result")).get("isError"));
        } finally {
            base = saved;
            t.stop();
            limit.close();
        }
    }

    /** subscriptions/listen is a stream that starts with its acknowledgment and that the server answers as it stops. */
    @Test
    void listensUntilTheServerStops() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/mcp")).timeout(Duration.ofSeconds(30))
            .POST(HttpRequest.BodyPublishers.ofString(modern("\"s\"", "subscriptions/listen", "\"notifications\": {\"toolsListChanged\": true}")))
            .header("Authorization", "Bearer " + TOKEN).header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", "2026-07-28").header("Mcp-Method", "subscriptions/listen").build();
        HttpResponse<java.util.stream.Stream<String>> r = client.send(request, HttpResponse.BodyHandlers.ofLines());
        assertEquals("text/event-stream", r.headers().firstValue("Content-Type").orElseThrow());
        // An event stream sends its own headers, and must keep the ones every response has.
        assertHardened(r.headers(), "event stream");
        Iterator<String> lines = r.body().filter(l -> l.startsWith("data: ")).map(l -> l.substring(6)).iterator();
        // Without --watch, the tools never change: nothing to agree to.
        assertEquals(Json.parse("""
            {"jsonrpc": "2.0", "method": "notifications/subscriptions/acknowledged",
              "params": {"_meta": {"io.modelcontextprotocol/subscriptionId": "s"}, "notifications": {}}}
            """), Json.parse(lines.next()));
        transport.stop();
        Map<?, ?> closing = (Map<?, ?>) Json.parse(lines.next());
        assertEquals("s", closing.get("id"));
        assertEquals("s", ((Map<?, ?>) ((Map<?, ?>) closing.get("result")).get("_meta")).get(McpServer.SUBSCRIPTION_ID));
        assertFalse(lines.hasNext());
    }

    /** Modern requests share their tasks, whose ids cannot be guessed; a legacy session does not see them. */
    @Test
    void modernRequestsShareTasks() throws Exception {
        McpServer s = server(0, watchdog, 1, 1);
        s.tasks(50, System::currentTimeMillis);
        HttpTransport t = new HttpTransport(s, new HttpTransport.Config("127.0.0.1", 0, TOKEN, List.of()),
            HttpTransport.jsonLog(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)));
        String saved = base;
        try {
            base = "http://127.0.0.1:" + t.start();
            HttpResponse<String> r = postModern(modern(1, "tools/call", "\"name\": \"spin\", \"arguments\": {\"n\": 1000000000000000}",
                "{\"extensions\": {\"io.modelcontextprotocol/tasks\": {}}}"), "tools/call", "spin");
            Map<?, ?> task = (Map<?, ?>) answerOf(r).get("result");
            assertEquals("task", task.get("resultType"), r.body());
            String id = (String) task.get("taskId");
            assertTrue(id.matches("[0-9a-f]{32}"), id);
            r = postModern(modern(1, "tasks/get", "\"taskId\": \"" + id + "\""), "tasks/get", null);
            assertEquals("working", ((Map<?, ?>) answerOf(r).get("result")).get("status"), r.body());
            String session = initialize();
            r = post(session, "{\"jsonrpc\": \"2.0\", \"id\": 2, \"method\": \"tasks/get\", \"params\": {\"taskId\": \"" + id + "\"}}");
            assertEquals(McpServer.INVALID_PARAMS, errorCode(r));
            r = postModern(modern(3, "tasks/cancel", "\"taskId\": \"" + id + "\""), "tasks/cancel", null);
            assertEquals("cancelled", ((Map<?, ?>) answerOf(r).get("result")).get("status"), r.body());
        } finally {
            base = saved;
            t.stop();
        }
    }

    private static int cli(String... args) {
        return CliRun.withInput("", args).code();
    }
}
