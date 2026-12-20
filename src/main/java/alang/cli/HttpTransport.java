package alang.cli;

import alang.util.Json;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.*;
import java.security.spec.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.regex.*;
import javax.net.ssl.*;

/**
 * `alang serve --http`: the tools of {@link McpServer} over MCP's Streamable HTTP transport, for a host that
 * reaches the server over the network rather than starting it as a child process.
 *
 * <ul>
 *   <li>{@code POST /mcp} takes one JSON-RPC message. A request is answered with one JSON response
 *       ({@code application/json}); a notification or a response gets 202 and no body.</li>
 *   <li>A modern request (revision 2026-07-28, {@link McpServer#MODERN_VERSIONS}) stands alone: no session, its
 *       revision and capabilities in its _meta, mirrored by the {@code MCP-Protocol-Version}, {@code Mcp-Method}
 *       and {@code Mcp-Name} headers, which must match the body (400 and -32020 otherwise). A call still running
 *       after {@link #STREAM_AFTER_MILLIS} is answered as an event stream instead ({@code text/event-stream}),
 *       kept alive with a comment each {@link #KEEPALIVE_MILLIS}, and a client that closes it cancels the call.
 *       {@code subscriptions/listen} is such a stream too, of the change notifications the client asked for.</li>
 *   <li>A legacy request opens with {@code initialize}, which starts a session whose id comes back in the
 *       {@code Mcp-Session-Id} header; every later message carries it, so that the request ids and cancellations
 *       of two clients never meet. {@code DELETE /mcp} ends the session, stopping its calls. {@code GET /mcp} is
 *       405: such a session hears nothing of the server's own, so its tools' listChanged capability is false.</li>
 *   <li>{@code GET /health} says the server is up, without authentication, for a load balancer; its version and
 *       what it serves only to a request that the server would admit to {@code /mcp}.</li>
 *   <li>{@code GET /metrics} gives counters in the Prometheus text format.</li>
 * </ul>
 *
 * <p>With a certificate and its key ({@code --tls-cert}, {@code --tls-key}) the server speaks HTTPS, and only
 * TLS 1.3 or newer ({@link #protocols}): a client that offers nothing newer than TLS 1.2 is refused in the handshake.
 * Its key exchange prefers the hybrid post-quantum groups ({@link #namedGroups}) whenever the JDK has them, as from
 * Java 27, so that traffic recorded today cannot be decrypted by a quantum computer later; with
 * {@code --tls-pq-only} a client that offers none of them is refused too.
 *
 * <p>With a token ({@code --token-file}), every request but {@code /health} needs
 * {@code Authorization: Bearer TOKEN}. Without one the server only listens on a loopback address, and refuses a
 * request whose {@code Host} is not localhost or a loopback address: a web page whose name an attacker points at
 * 127.0.0.1 (DNS rebinding) still sends its own name, and sends no {@code Origin} on a GET. A request with an
 * {@code Origin} header is refused unless that origin is allowed, or is on this machine while the server listens
 * only there, as MCP asks against DNS rebinding. A client has {@link #MAX_REQUEST_SECONDS} to send its request.
 *
 * <p>Each request, each tool call and everything else the server logs (reloads with --watch, what a client was
 * not told) is one line of JSON on its {@link ServeLog}, which alone writes to the log stream. This class, with
 * {@link McpServer} and {@link Watchdog}, is the host-facing edge of the toolchain: it alone reads the clock
 * (for the log and the metrics), draws random numbers (for session ids) and uses the JDK's HTTP server (see
 * ArchitectureTest). A tool call runs exactly as `alang call` runs it.
 */
final class HttpTransport implements McpServer.Observer {
    /** The path of the MCP endpoint. */
    static final String ENDPOINT = "/mcp";

    /** The largest message body taken: 4 MiB, well above the largest arguments a tool can take in practice. */
    static final int MAX_BODY = 4 << 20;

    /** The most sessions at once; when full, the one idle longest without a running call makes way. */
    static final int MAX_SESSIONS = 1024;

    /** A session unused this long (ns) ends on its own. */
    static final long SESSION_IDLE_NANOS = 3600L * 1_000_000_000L;

    /** How long (s) stopping waits for requests in progress. */
    private static final int DRAIN_SECONDS = 5;

    /** How long (ms) a modern request waits for its answer before it is answered as an event stream instead. */
    static final long STREAM_AFTER_MILLIS = 1000;

    /** How often (ms) an event stream of a call gets a comment, so that a client that went away is noticed. */
    static final long KEEPALIVE_MILLIS = 1000;

    /** How often (ms) a subscriptions/listen stream gets a comment while no notification comes. */
    static final long LISTEN_KEEPALIVE_MILLIS = 15_000;

    /** The oldest TLS version spoken with --tls-cert and --tls-key; any newer one the JDK has is spoken too. */
    static final String TLS_PROTOCOL = "TLSv1.3";

    /**
     * The hybrid key exchanges of TLS 1.3, each an elliptic-curve one and ML-KEM (FIPS 203) at once, so that a key
     * stays secret unless both are broken: the first is the one browsers, OpenSSL 3.5 and Java 27 prefer.
     */
    static final List<String> PQ_GROUPS = List.of("X25519MLKEM768", "SecP256r1MLKEM768", "SecP384r1MLKEM1024");

    /**
     * The key exchanges to offer, most preferred first: each of {@link #PQ_GROUPS} that the JDK enables (its
     * {@code supported} groups: Java 27 enables X25519MLKEM768 alone, unless {@code jdk.tls.namedGroups} names
     * more), then, unless {@code pqOnly}, its {@code defaults} (its classical groups, which a client without
     * post-quantum support needs). Empty when {@code pqOnly} and the JDK has no post-quantum group.
     */
    static String[] namedGroups(String[] supported, String[] defaults, boolean pqOnly) {
        List<String> has = Arrays.asList(supported);
        List<String> groups = new ArrayList<>(PQ_GROUPS.stream().filter(has::contains).toList());
        if (!pqOnly) {
            for (String g : defaults) if (!groups.contains(g)) groups.add(g);
        }
        return groups.toArray(String[]::new);
    }

    /** Whether {@code groups} has a post-quantum key exchange. */
    static boolean postQuantum(String[] groups) {
        return Arrays.stream(groups).anyMatch(PQ_GROUPS::contains);
    }

    /** A TLS version as the JDK names it: TLSv1.3, and, in a JDK to come, TLSv1.4 or TLSv2. */
    private static final Pattern TLS_VERSION = Pattern.compile("TLSv(\\d+)(?:\\.(\\d+))?");

    /**
     * The versions of {@code supported} (as the JDK names them) that are {@link #TLS_PROTOCOL} or newer, in their
     * order. Anything else, SSLv3, TLSv1 to TLSv1.2 and the SSLv2Hello pseudo-protocol included, is left out.
     */
    static String[] protocols(String[] supported) {
        return Arrays.stream(supported).filter(p -> {
            Matcher m = TLS_VERSION.matcher(p);
            if (!m.matches()) return false;
            int major = Integer.parseInt(m.group(1));
            int minor = m.group(2) == null ? 0 : Integer.parseInt(m.group(2));
            return major > 1 || major == 1 && minor >= 3;
        }).toArray(String[]::new);
    }

    /**
     * The JDK's HTTP server reads this property, once, as the most seconds a client may take to send one request,
     * its headers and its body. It has no limit by default, so a client that sends a request a byte at a time, or
     * never ends its headers (slowloris), would hold its connection forever, before the token is even checked.
     * Once the request is read the limit no longer applies: a long call, or an event stream, runs as long as it
     * takes, and a kept-alive connection may wait for its next request as long as the server's idle limit allows.
     */
    static final String REQUEST_DEADLINE_PROPERTY = "sun.net.httpserver.maxReqTime";

    /** The default of {@link #REQUEST_DEADLINE_PROPERTY}: enough to send {@link #MAX_BODY} bytes at about 1 Mbit/s. */
    static final long MAX_REQUEST_SECONDS = 30;

    static {
        // Before the JDK's HTTP server first reads its configuration; a value the operator gave with -D stays.
        if (System.getProperty(REQUEST_DEADLINE_PROPERTY) == null) {
            System.setProperty(REQUEST_DEADLINE_PROPERTY, Long.toString(MAX_REQUEST_SECONDS));
        }
    }

    /** The seconds a client has to send a request, as the JDK's HTTP server reads them. */
    static long requestDeadlineSeconds() {
        return Long.parseLong(System.getProperty(REQUEST_DEADLINE_PROPERTY).strip());
    }

    /**
     * How the server is set up: where it listens, the token (null: none), the origins allowed besides its own, and
     * for HTTPS the PEM text of the certificate chain and of its private key (both null: plain HTTP), and whether
     * HTTPS refuses a client that offers no post-quantum key exchange.
     */
    record Config(String host, int port, String token, List<String> allowedOrigins, String tlsCert, String tlsKey,
                  boolean pqOnly) {
        /** Plain HTTP. */
        Config(String host, int port, String token, List<String> allowedOrigins) {
            this(host, port, token, allowedOrigins, null, null, false);
        }

        /** HTTPS that also speaks a classical key exchange to a client that has no post-quantum one. */
        Config(String host, int port, String token, List<String> allowedOrigins, String tlsCert, String tlsKey) {
            this(host, port, token, allowedOrigins, tlsCert, tlsKey, false);
        }
    }

    private final McpServer mcp;
    private final Config config;
    private final ServeLog log;
    private final boolean loopbackOnly;
    private final byte[] token;
    /** The key exchanges HTTPS offers, most preferred first; null for plain HTTP. */
    private final String[] groups;
    /** What serves HTTPS, or null for plain HTTP. */
    private final SSLContext tls;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Entry> sessions = new ConcurrentHashMap<>();
    private final CountDownLatch stopped = new CountDownLatch(1);
    private HttpServer server;
    private ExecutorService handlers;

    /**
     * The requests whose handler has not returned, and whether stopping has begun, guarded by {@link #drain}.
     * Stopping waits for these, not for the JDK's own count: in JDK 21 an event stream whose client went away
     * never leaves that count (ChunkedOutputStream.close throws before it reports the exchange finished), so
     * {@code HttpServer.stop(n)} would wait all n seconds once any client had closed a stream.
     */
    private final Object drain = new Object();
    private int handling;
    private boolean draining;

    // Metrics.
    private final Map<String, LongAdder> requests = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> calls = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> steps = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> callNanos = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> callCount = new ConcurrentHashMap<>();
    private final AtomicLong inFlight = new AtomicLong();

    /** A session and when it was last used (System.nanoTime). */
    private static final class Entry {
        final McpServer.Session session;
        volatile long lastUsed;

        Entry(McpServer.Session session, long now) {
            this.session = session;
            this.lastUsed = now;
        }
    }

    /** A transport that logs on {@code log}, a JSON log ({@link #jsonLog}): a log of text is refused. */
    HttpTransport(McpServer mcp, Config config, ServeLog log) {
        if (!log.isJson()) throw new IllegalArgumentException("the log of --http is JSON lines: give it HttpTransport.jsonLog");
        this.mcp = mcp;
        this.config = config;
        this.log = log;
        this.loopbackOnly = isLoopback(config.host());
        this.token = config.token() == null ? null : config.token().getBytes(StandardCharsets.UTF_8);
        if (token == null && !loopbackOnly) {
            throw new IllegalArgumentException("listening on " + config.host() + " needs a token (--token-file): "
                + "without one, anyone who can reach the port could call the tools");
        }
        if ((config.tlsCert() == null) != (config.tlsKey() == null)) {
            throw new IllegalArgumentException("--tls-cert and --tls-key go together: HTTPS needs the certificate and its key");
        }
        if (config.pqOnly() && config.tlsCert() == null) {
            throw new IllegalArgumentException("--tls-pq-only goes with --tls-cert and --tls-key: plain HTTP has no key exchange");
        }
        this.tls = config.tlsCert() == null ? null : tls(config.tlsCert(), config.tlsKey());
        this.groups = tls == null ? null : namedGroups(tls.getSupportedSSLParameters().getNamedGroups(),
            tls.getDefaultSSLParameters().getNamedGroups(), config.pqOnly());
        if (groups != null && groups.length == 0) {
            throw new IllegalArgumentException("--tls-pq-only: this Java (" + System.getProperty("java.version") + ") has no "
                + "post-quantum key exchange (" + String.join(", ", PQ_GROUPS) + "), which comes with Java 27: serve on a "
                + "newer Java, or behind a proxy that offers X25519MLKEM768");
        }
        mcp.observe(this);
        mcp.logTo(log);
        // Modern requests share their tasks: an id that cannot be guessed keeps a client to its own.
        mcp.taskIds(() -> {
            byte[] bytes = new byte[16];
            random.nextBytes(bytes);
            return HexFormat.of().formatHex(bytes);
        });
    }

    /** Whether {@code host} names only this machine. */
    static boolean isLoopback(String host) {
        try {
            for (InetAddress a : InetAddress.getAllByName(host)) if (!a.isLoopbackAddress()) return false;
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Starts listening; returns the port, which is the one asked for unless that was 0. */
    int start() throws IOException {
        mcp.start();
        InetSocketAddress address = new InetSocketAddress(config.host(), config.port());
        if (tls == null) {
            server = HttpServer.create(address, 64);
        } else {
            HttpsServer https = HttpsServer.create(address, 64);
            https.setHttpsConfigurator(new HttpsConfigurator(tls) {
                @Override
                public void configure(HttpsParameters params) {
                    SSLParameters p = tls.getDefaultSSLParameters();
                    p.setProtocols(protocols(tls.getSupportedSSLParameters().getProtocols()));
                    p.setNamedGroups(groups);
                    params.setSSLParameters(p);
                }
            });
            server = https;
        }
        // A request waiting for its call holds a thread; virtual ones make that cheap, and the calls themselves
        // are bounded by McpServer's workers and queue.
        handlers = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(handlers);
        server.createContext("/", this::exchange);
        server.start();
        int port = server.getAddress().getPort();
        Map<String, Object> listening = Json.obj("event", "listening", "version", Main.VERSION, "host", config.host(), "port", port,
            "endpoint", ENDPOINT, "auth", token != null, "tls", tls == null ? false : TLS_PROTOCOL, "tools", mcp.toolCount(),
            "skills", mcp.skillCount(), "workers", mcp.workerCount());
        if (tls != null) {
            listening.put("key_exchange", List.of(groups));
            listening.put("post_quantum", postQuantum(groups));
        }
        if (token == null) {
            listening.put("warning", "no --token-file: every process and user on this machine can call the tools; "
                + "give --token-file to require a token");
        } else if (tls == null && !loopbackOnly) {
            listening.put("warning", "the token crosses the network in plain text: give --tls-cert and --tls-key, "
                + "or serve behind a proxy that terminates TLS");
        } else if (tls != null && !postQuantum(groups)) {
            listening.put("warning", "this Java (" + System.getProperty("java.version") + ") has no post-quantum key "
                + "exchange: traffic recorded now could be decrypted once a quantum computer can break X25519; serve on "
                + "Java 27 or newer, or behind a proxy that offers X25519MLKEM768");
        }
        logEvent(listening);
        return port;
    }

    /** Stops the server when the JVM is asked to end (SIGINT, SIGTERM), letting calls in progress finish. */
    void stopOnShutdown() {
        Runtime.getRuntime().addShutdownHook(new Thread(this::stop, "alang-shutdown"));
    }

    /** Blocks until {@link #stop}; if this thread is interrupted, stops the server first. */
    void await() {
        try {
            stopped.await();
        } catch (InterruptedException e) {
            stop();
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Stops listening, ends the sessions and waits, for at most {@link #DRAIN_SECONDS}, for the requests in
     * progress; a request that comes meanwhile is answered 503.
     */
    synchronized void stop() {
        if (stopped.getCount() == 0) return;
        synchronized (drain) {
            draining = true;
        }
        // So that each listening client hears the stream ended, and its request lets the server stop.
        mcp.endSubscriptions();
        if (server != null) {
            awaitHandlers(System.nanoTime() + TimeUnit.SECONDS.toNanos(DRAIN_SECONDS));
            server.stop(0);
        }
        mcp.stopSharedTasks("the server is shutting down");
        for (Entry e : sessions.values()) mcp.endSession(e.session, "the server is shutting down");
        sessions.clear();
        mcp.stop();
        if (handlers != null) handlers.shutdown();
        logEvent(Json.obj("event", "stopped"));
        stopped.countDown();
    }

    /** Waits until no request is in progress, or until {@code deadline} (System.nanoTime). */
    private void awaitHandlers(long deadline) {
        synchronized (drain) {
            for (long left = deadline - System.nanoTime(); handling > 0 && left > 0; left = deadline - System.nanoTime()) {
                try {
                    TimeUnit.NANOSECONDS.timedWait(drain, left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    // =================================================================== requests

    /**
     * The headers of every response the server makes (Java's HTTP server answers a request too malformed to reach it with
     * none of them). What the server answers is data for a client, never a page: a browser must not
     * sniff a reflected Origin or session id as HTML, run or frame anything in it, and no cache, a browser's or a
     * proxy's, may keep a tool's result, which can hold what only its caller should see.
     */
    static final Map<String, String> SECURITY_HEADERS = Map.of(
        "X-Content-Type-Options", "nosniff",
        "Cache-Control", "no-store",
        "Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'");

    /** Serves {@code ex}, counted in {@link #handling}; once the server is stopping, answers 503 instead. */
    private void exchange(HttpExchange ex) throws IOException {
        SECURITY_HEADERS.forEach(ex.getResponseHeaders()::set);
        boolean refused;
        synchronized (drain) {
            refused = draining;
            if (!refused) handling++;
        }
        if (refused) {
            try {
                ex.getResponseHeaders().set("Connection", "close");
                respond(ex, null, 503, Json.obj("error", "the server is shutting down"));
            } finally {
                ex.close();
            }
            return;
        }
        try {
            serve(ex);
        } finally {
            synchronized (drain) {
                if (--handling == 0) drain.notifyAll();
            }
        }
    }

    private void serve(HttpExchange ex) throws IOException {
        long start = System.nanoTime();
        Map<String, Object> entry = Json.obj("event", "request", "method", ex.getRequestMethod(),
            "path", ex.getRequestURI().getPath());
        String client = client(ex);
        if (client != null) entry.put("client", client);
        int status;
        try {
            status = route(ex, entry);
        } catch (RuntimeException e) {
            entry.put("error", e.toString());
            status = respond(ex, entry, 500, Json.obj("error", "internal error"));
        } finally {
            ex.close();
        }
        entry.put("status", status);
        entry.put("ms", (System.nanoTime() - start) / 1_000_000);
        requests.computeIfAbsent(String.valueOf(status), k -> new LongAdder()).increment();
        logEvent(entry);
    }

    private int route(HttpExchange ex, Map<String, Object> entry) throws IOException {
        String path = ex.getRequestURI().getPath();
        String method = ex.getRequestMethod();
        if (path.equals("/health")) {
            if (!method.equals("GET")) return notAllowed(ex, entry, "GET");
            // Anyone may ask whether the server is up; only a request that every other path would admit learns what it
            // serves, so that a stranger, or a page rebound to 127.0.0.1, cannot read the version to look up its flaws.
            // A wrong token is refused as everywhere else, so that guessing it here is counted and logged as a 401.
            if (ex.getRequestHeaders().containsKey("Authorization") && !authorized(ex.getRequestHeaders())) return unauthorized(ex, entry);
            Map<String, Object> health = Json.obj("status", "ok");
            if (admitted(ex.getRequestHeaders())) {
                health.putAll(Json.obj("version", Main.VERSION, "tools", mcp.toolCount(), "skills", mcp.skillCount()));
            }
            return respond(ex, entry, 200, health);
        }
        String host = ex.getRequestHeaders().getFirst("Host");
        if (!hostAllowed(host)) {
            entry.put("host", host);
            return respond(ex, entry, 403, Json.obj("error", "the request is addressed to " + host + ", not to this machine: "
                + "without a token the server answers only requests to localhost or a loopback address, against DNS "
                + "rebinding; give --token-file to reach it by another name"));
        }
        String origin = ex.getRequestHeaders().getFirst("Origin");
        if (origin != null && !originAllowed(origin)) {
            entry.put("origin", origin);
            return respond(ex, entry, 403, Json.obj("error", "origin not allowed: " + origin));
        }
        if (!authorized(ex.getRequestHeaders())) return unauthorized(ex, entry);
        if (path.equals("/metrics")) {
            if (!method.equals("GET")) return notAllowed(ex, entry, "GET");
            byte[] body = metrics().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "text/plain; version=0.0.4; charset=utf-8");
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
            return 200;
        }
        if (!path.equals(ENDPOINT)) return respond(ex, entry, 404, Json.obj("error", "not found; the MCP endpoint is " + ENDPOINT));
        String version = ex.getRequestHeaders().getFirst("MCP-Protocol-Version");
        if (version != null && !McpServer.PROTOCOL_VERSIONS.contains(version) && !method.equals("POST")) {
            return respond(ex, entry, 400, McpServer.unsupportedVersion(null, version));
        }
        return switch (method) {
            case "POST" -> post(ex, entry);
            case "DELETE" -> delete(ex, entry);
            default -> notAllowed(ex, entry, "POST, DELETE");
        };
    }

    private int post(HttpExchange ex, Map<String, Object> entry) throws IOException {
        byte[] body = readBody(ex.getRequestBody());
        if (body == null) return respond(ex, entry, 413, Json.obj("error", "the message is larger than " + MAX_BODY + " bytes"));
        Object message = parseQuietly(body);
        String rpc = message instanceof Map<?, ?> m && m.get("method") instanceof String s ? s : null;
        if (rpc != null) entry.put("rpc", rpc);
        if (rpc != null && rpc.equals("tools/call") && ((Map<?, ?>) message).get("params") instanceof Map<?, ?> p
                && p.get("name") instanceof String tool) {
            entry.put("tool", tool);
        }
        Object rid = message instanceof Map<?, ?> m ? m.get("id") : null;
        // So that a call's entry, which has the same "id", can be matched with the request that asked for it.
        Object loggedId = ServeLog.loggedId(rid);
        if (loggedId != null) entry.put("id", loggedId);
        Object params = message instanceof Map<?, ?> m ? m.get("params") : null;
        String version = ex.getRequestHeaders().getFirst("MCP-Protocol-Version");
        if (version != null && !McpServer.PROTOCOL_VERSIONS.contains(version)) {
            return respond(ex, entry, 400, McpServer.unsupportedVersion(rid, version));
        }
        if (version != null && McpServer.MODERN_VERSIONS.contains(version) || McpServer.isModern(params)) {
            // A modern request stands alone, so a body that is not one JSON object is answered here, as JSON-RPC asks.
            if (message == null) return respond(ex, entry, 400, McpServer.error(null, McpServer.PARSE_ERROR, "the message is not valid JSON"));
            if (!(message instanceof Map<?, ?> m)) {
                return respond(ex, entry, 400, McpServer.error(null, McpServer.INVALID_REQUEST, "a message must be a JSON object"));
            }
            return modern(ex, entry, body, m, version);
        }
        String id = ex.getRequestHeaders().getFirst("Mcp-Session-Id");
        Entry session;
        boolean created = false;
        if ("initialize".equals(rpc)) {
            id = newSession();
            if (id == null) return respond(ex, entry, 503, Json.obj("error", "too many sessions (" + MAX_SESSIONS + "); end one with DELETE"));
            session = sessions.get(id);
            created = true;
        } else if (id == null) {
            return respond(ex, entry, 400, Json.obj("error", "the Mcp-Session-Id header is missing: send initialize first"));
        } else {
            session = sessions.get(id);
            if (session == null) return respond(ex, entry, 404, Json.obj("error", "no session " + id + ": it ended; initialize again"));
            session.lastUsed = System.nanoTime();
        }
        String sessionId = id;
        entry.put("session", sessionId);
        if (message == null && new String(body, StandardCharsets.UTF_8).isBlank()) {
            // Over stdio a blank line only separates messages; over HTTP the body is the message, so it is missing.
            return respond(ex, entry, 200, McpServer.error(null, McpServer.PARSE_ERROR, "the message is empty: a POST carries one JSON-RPC message"));
        }
        CompletableFuture<Map<String, Object>> later = new CompletableFuture<>();
        Map<String, Object> answer = mcp.handle(session.session, body, later::complete);
        if (answer == McpServer.PENDING) {
            try {
                answer = later.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                answer = null;
            } catch (ExecutionException e) {
                answer = null;
            }
            if (answer == null) answer = McpServer.error(rid, McpServer.REQUEST_CANCELLED, "the call was cancelled");
        }
        if (created) {
            if (answer != null && answer.containsKey("error")) {
                sessions.remove(sessionId);
                mcp.endSession(session.session, "initialize failed");
            } else {
                ex.getResponseHeaders().set("Mcp-Session-Id", sessionId);
            }
        }
        if (answer == null) {
            ex.sendResponseHeaders(202, -1);
            return 202;
        }
        return respond(ex, entry, 200, answer);
    }

    /**
     * A modern request: its headers checked against its body, then served on its own, in a session that ends with
     * it (its tasks outlive it). The answer is JSON, unless it takes longer than {@link #STREAM_AFTER_MILLIS} or
     * the request is subscriptions/listen: then an event stream, which a client cancels by closing it.
     */
    private int modern(HttpExchange ex, Map<String, Object> entry, byte[] body, Map<?, ?> message, String version)
            throws IOException {
        Object id = message.get("id");
        if (!message.containsKey("id")) {
            // A notification: the core revision sends none over HTTP (a client cancels by closing a stream).
            ex.sendResponseHeaders(202, -1);
            return 202;
        }
        Object params = message.get("params");
        String asked = McpServer.version(params);
        if (asked == null) {
            return respond(ex, entry, 400, McpServer.error(id, McpServer.INVALID_PARAMS, "a request of revision " + version
                + " needs \"" + McpServer.PROTOCOL_VERSION + "\" in its params' _meta"));
        }
        String mismatch = headerMismatch(ex.getRequestHeaders(), message, version, asked);
        if (mismatch != null) return respond(ex, entry, 400, McpServer.error(id, McpServer.HEADER_MISMATCH, "Header mismatch: " + mismatch));
        String rpc = (String) message.get("method");
        EventStream stream = new EventStream(ex);
        McpServer.Session session = mcp.requestSession(stream::sendQuietly);
        try {
            CompletableFuture<Map<String, Object>> later = new CompletableFuture<>();
            Map<String, Object> answer = mcp.handle(session, body, later::complete);
            if (answer == McpServer.PENDING) {
                boolean listen = "subscriptions/listen".equals(rpc);
                if (listen) entry.put("stream", true);
                answer = await(later, stream, listen);
                if (stream.started()) {
                    entry.put("stream", true);
                    // A client that went away hears nothing more; one still there gets the answer, if there is one.
                    if (answer != null) stream.sendQuietly(answer);
                    stream.close();
                    return 200;
                }
                if (answer == null) answer = McpServer.error(id, McpServer.REQUEST_CANCELLED, "the call was cancelled");
            }
            if (answer == null) {
                ex.sendResponseHeaders(202, -1);
                return 202;
            }
            return respond(ex, entry, status(answer), answer);
        } finally {
            mcp.endSession(session, "the client went away");
        }
    }

    /**
     * The answer {@code later} gives, or null once the client has gone away. A call that has not ended after
     * {@link #STREAM_AFTER_MILLIS}, and a listen stream at once, turn into an event stream, kept alive with
     * comments, through which a client that closes it is noticed.
     */
    private static Map<String, Object> await(CompletableFuture<Map<String, Object>> later, EventStream stream, boolean listen) {
        long wait = listen ? LISTEN_KEEPALIVE_MILLIS : KEEPALIVE_MILLIS;
        try {
            if (!listen && !stream.started()) {
                try {
                    return later.get(STREAM_AFTER_MILLIS, TimeUnit.MILLISECONDS);
                } catch (TimeoutException e) {
                    // On to the stream.
                }
            }
            if (!stream.start()) return null;
            while (true) {
                try {
                    return later.get(wait, TimeUnit.MILLISECONDS);
                } catch (TimeoutException e) {
                    if (!stream.comment()) return null;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException e) {
            return null;
        }
    }

    /** The HTTP status of a modern JSON-RPC answer: 400 for MCP's own errors of the request, 404 for an unknown method. */
    private static int status(Map<String, Object> answer) {
        if (!(answer.get("error") instanceof Map<?, ?> e) || !(e.get("code") instanceof Number n)) return 200;
        return switch (n.intValue()) {
            case McpServer.HEADER_MISMATCH, McpServer.UNSUPPORTED_PROTOCOL_VERSION, -32021 -> 400;
            case McpServer.METHOD_NOT_FOUND -> 404;
            default -> n.intValue() == McpServer.INVALID_PARAMS && missingMeta(e) ? 400 : 200;
        };
    }

    /** Whether the error says the request's _meta lacks what a modern request must carry. */
    private static boolean missingMeta(Map<?, ?> error) {
        return error.get("message") instanceof String m && m.contains(McpServer.CLIENT_CAPABILITIES);
    }

    /**
     * What is wrong with the headers of modern request {@code message}, or null: the revision, the method and, for
     * a request that names a tool, resource or prompt, that name must be there and be the body's.
     */
    static String headerMismatch(Headers h, Map<?, ?> message, String version, String asked) {
        if (version == null) return "the MCP-Protocol-Version header is missing";
        if (!version.equals(asked)) return "MCP-Protocol-Version header value '" + version + "' does not match body value '" + asked + "'";
        String method = h.getFirst("Mcp-Method");
        Object rpc = message.get("method");
        if (method == null) return "the Mcp-Method header is missing";
        if (!method.equals(rpc)) return "Mcp-Method header value '" + method + "' does not match body value '" + rpc + "'";
        String field = switch (method) {
            case "tools/call", "prompts/get" -> "name";
            case "resources/read" -> "uri";
            default -> null;
        };
        if (field == null || !(message.get("params") instanceof Map<?, ?> p) || !(p.get(field) instanceof String value)) return null;
        String name = h.getFirst("Mcp-Name");
        if (name == null) return "the Mcp-Name header is missing";
        String decoded = headerValue(name);
        if (decoded == null) return "the Mcp-Name header is not valid Base64: " + name;
        if (!decoded.equals(value)) return "Mcp-Name header value '" + decoded + "' does not match body value '" + value + "'";
        return null;
    }

    /** A header value, decoded if written as {@code =?base64?...?=}; null if that is not valid UTF-8 Base64. */
    static String headerValue(String value) {
        if (!value.startsWith("=?base64?") || !value.endsWith("?=") || value.length() < 11) return value;
        try {
            return alang.util.Utf8.decode(Base64.getDecoder().decode(value.substring(9, value.length() - 2)));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * The response of one modern request as Server-Sent Events, once {@link #start}ed: each message one event,
     * comments between them. Writing to a client that went away fails, and the stream then takes nothing more.
     */
    private static final class EventStream {
        private final HttpExchange ex;
        private OutputStream out;
        private boolean broken;

        EventStream(HttpExchange ex) {
            this.ex = ex;
        }

        synchronized boolean started() {
            return out != null;
        }

        /** Sends the headers of the stream, unless it started already; false if the client is gone. */
        synchronized boolean start() {
            if (out != null) return !broken;
            try {
                Headers h = ex.getResponseHeaders();
                // Cache-Control is no-store, as for every response (SECURITY_HEADERS).
                h.set("Content-Type", "text/event-stream");
                h.set("X-Accel-Buffering", "no");
                ex.sendResponseHeaders(200, 0);
                out = ex.getResponseBody();
                return true;
            } catch (IOException e) {
                broken = true;
                return false;
            }
        }

        /** Sends {@code message} as one event, starting the stream if need be. */
        synchronized void sendQuietly(Map<String, Object> message) {
            if (start()) write("data: " + Json.write(message) + "\n\n");
        }

        /** A comment, which the client ignores; false if the client is gone. */
        synchronized boolean comment() {
            return write(":\n\n");
        }

        private boolean write(String text) {
            if (broken) return false;
            try {
                out.write(text.getBytes(StandardCharsets.UTF_8));
                out.flush();
                return true;
            } catch (IOException e) {
                broken = true;
                return false;
            }
        }

        synchronized void close() {
            if (out == null) return;
            try {
                out.close();
            } catch (IOException e) {
                broken = true;
            }
        }
    }

    private int delete(HttpExchange ex, Map<String, Object> entry) throws IOException {
        String id = ex.getRequestHeaders().getFirst("Mcp-Session-Id");
        if (id == null) return respond(ex, entry, 400, Json.obj("error", "the Mcp-Session-Id header is missing"));
        entry.put("session", id);
        Entry e = sessions.remove(id);
        if (e == null) return respond(ex, entry, 404, Json.obj("error", "no session " + id));
        mcp.endSession(e.session, "the client ended the session");
        ex.sendResponseHeaders(204, -1);
        return 204;
    }

    // =================================================================== sessions

    /** The id of a new session, after ending idle ones; null when all {@link #MAX_SESSIONS} are busy. */
    private synchronized String newSession() {
        long now = System.nanoTime();
        sessions.entrySet().removeIf(e -> {
            boolean idle = now - e.getValue().lastUsed > SESSION_IDLE_NANOS && !e.getValue().session.busy();
            if (idle) {
                mcp.endSession(e.getValue().session, "the session expired");
                logEvent(Json.obj("event", "session_ended", "session", e.getKey(), "reason", "expired"));
            }
            return idle;
        });
        if (sessions.size() >= MAX_SESSIONS) {
            String oldest = null;
            long oldestUse = Long.MAX_VALUE;
            for (Map.Entry<String, Entry> e : sessions.entrySet()) {
                if (!e.getValue().session.busy() && e.getValue().lastUsed < oldestUse) {
                    oldest = e.getKey();
                    oldestUse = e.getValue().lastUsed;
                }
            }
            if (oldest == null) return null;
            mcp.endSession(sessions.remove(oldest).session, "too many sessions");
            // A client still holding it finds it gone: say which, and why, for whoever wonders.
            logEvent(Json.obj("event", "session_ended", "session", oldest, "reason", "evicted"));
        }
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        String id = HexFormat.of().formatHex(bytes);
        sessions.put(id, new Entry(mcp.newSession(null), now));
        return id;
    }

    // =================================================================== TLS

    private static final Pattern PEM = Pattern.compile("-----BEGIN ([A-Z0-9 ]+)-----([A-Za-z0-9+/=\\s]*)-----END \\1-----");

    /**
     * The context that serves HTTPS with TLS 1.3 from the PEM text of a certificate chain (the server's own
     * certificate first, as in a fullchain.pem) and of its private key, unencrypted PKCS#8 ("BEGIN PRIVATE KEY"):
     * RSA, EC or EdDSA. Throws IllegalArgumentException, saying what is wrong, when they cannot serve.
     */
    static SSLContext tls(String certPem, String keyPem) {
        List<X509Certificate> chain = new ArrayList<>();
        try {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            for (String[] block : pem(certPem)) {
                if (!block[0].equals("CERTIFICATE")) continue;
                chain.add((X509Certificate) cf.generateCertificate(new ByteArrayInputStream(block[1].getBytes(StandardCharsets.US_ASCII))));
            }
        } catch (CertificateException | IllegalArgumentException e) {
            throw new IllegalArgumentException("--tls-cert: not a valid PEM certificate: " + e.getMessage());
        }
        if (chain.isEmpty()) {
            throw new IllegalArgumentException("--tls-cert: no \"-----BEGIN CERTIFICATE-----\" block: give the server's "
                + "certificate in PEM, followed by any intermediate certificates");
        }
        PublicKey pub = chain.get(0).getPublicKey();
        PrivateKey key = privateKey(keyPem, pub.getAlgorithm());
        if (!pairs(key, pub)) throw new IllegalArgumentException("--tls-key is not the private key of the first certificate in --tls-cert");
        try {
            char[] password = "alang".toCharArray();  // the store lives only in memory
            KeyStore store = KeyStore.getInstance("PKCS12");
            store.load(null, null);
            store.setKeyEntry("server", key, password, chain.toArray(new X509Certificate[0]));
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(store, password);
            // "TLS": a context of every version the JDK speaks, which start() narrows to TLS 1.3 and newer.
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(kmf.getKeyManagers(), null, null);
            if (protocols(context.getSupportedSSLParameters().getProtocols()).length == 0) {
                throw new IllegalArgumentException("cannot serve TLS with --tls-cert and --tls-key: this Java speaks no TLS 1.3");
            }
            return context;
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalArgumentException("cannot serve TLS with --tls-cert and --tls-key: " + e.getMessage());
        }
    }

    /** Each PEM block of {@code text}: its label and its whole text, BEGIN and END lines included. */
    private static List<String[]> pem(String text) {
        List<String[]> blocks = new ArrayList<>();
        Matcher m = PEM.matcher(text);
        while (m.find()) blocks.add(new String[] {m.group(1), m.group()});
        return blocks;
    }

    /** The private key in {@code text}, of the algorithm of the certificate's public key. */
    private static PrivateKey privateKey(String text, String algorithm) {
        String convert = "; write it as unencrypted PKCS#8 with: openssl pkey -in KEY -out key.pem";
        for (String[] block : pem(text)) {
            switch (block[0]) {
                case "PRIVATE KEY" -> {
                    String base64 = block[1].replaceAll("-----[A-Z0-9 ]+-----", "");
                    try {
                        byte[] der = Base64.getMimeDecoder().decode(base64);
                        return KeyFactory.getInstance(algorithm).generatePrivate(new PKCS8EncodedKeySpec(der));
                    } catch (GeneralSecurityException | IllegalArgumentException e) {
                        throw new IllegalArgumentException("--tls-key: not a valid " + algorithm + " private key, as the certificate's "
                            + "public key is: " + e.getMessage());
                    }
                }
                case "ENCRYPTED PRIVATE KEY" -> throw new IllegalArgumentException("--tls-key: the key is encrypted" + convert);
                case "RSA PRIVATE KEY", "EC PRIVATE KEY" ->
                    throw new IllegalArgumentException("--tls-key: the key is in the older " + block[0] + " format" + convert);
                default -> { }
            }
        }
        throw new IllegalArgumentException("--tls-key: no \"-----BEGIN PRIVATE KEY-----\" block" + convert);
    }

    /** Whether {@code key} signs what {@code pub} verifies; true for a kind of key this cannot test, as the handshake will. */
    private static boolean pairs(PrivateKey key, PublicKey pub) {
        String algorithm = switch (key.getAlgorithm()) {
            case "RSA" -> "SHA256withRSA";
            case "EC" -> "SHA256withECDSA";
            case "EdDSA", "Ed25519", "Ed448" -> "EdDSA";
            default -> null;
        };
        if (algorithm == null) return true;
        try {
            byte[] probe = "alang tls".getBytes(StandardCharsets.US_ASCII);
            Signature signer = Signature.getInstance(algorithm);
            signer.initSign(key);
            signer.update(probe);
            byte[] signature = signer.sign();
            Signature verifier = Signature.getInstance(algorithm);
            verifier.initVerify(pub);
            verifier.update(probe);
            return verifier.verify(signature);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    // =================================================================== checks

    /**
     * Answers 401, asking for the bearer token. The log says whether a token came ("wrong") or none did
     * ("missing"), so that guessing it stands apart from a client that was not given it; the client is told neither.
     */
    private int unauthorized(HttpExchange ex, Map<String, Object> entry) throws IOException {
        entry.put("token", ex.getRequestHeaders().containsKey("Authorization") ? "wrong" : "missing");
        ex.getResponseHeaders().set("WWW-Authenticate", "Bearer");
        return respond(ex, entry, 401, Json.obj("error", "a valid Authorization: Bearer token is required"));
    }

    /** Whether a request with these headers passes every check {@link #route} makes before serving it. */
    private boolean admitted(Headers h) {
        String origin = h.getFirst("Origin");
        return hostAllowed(h.getFirst("Host")) && (origin == null || originAllowed(origin)) && authorized(h);
    }

    /** Whether a request addressed to {@code host} (the Host header, or null) may be served: any, with a token. */
    private boolean hostAllowed(String host) {
        return token != null || host == null || isLoopbackName(hostName(host));
    }

    /** Whether the request carries the token; always, when there is none. Compared in constant time. */
    private boolean authorized(Headers h) {
        if (token == null) return true;
        String auth = h.getFirst("Authorization");
        if (auth == null || !auth.regionMatches(true, 0, "Bearer ", 0, 7)) return false;
        return MessageDigest.isEqual(token, auth.substring(7).strip().getBytes(StandardCharsets.UTF_8));
    }

    /** The name in a Host header, lowercase, without its port: {@code [::1]} for {@code [::1]:8080}. */
    static String hostName(String host) {
        String h = host.strip().toLowerCase(Locale.ROOT);
        if (h.startsWith("[")) {
            int close = h.indexOf(']');
            return close < 0 ? h : h.substring(0, close + 1);
        }
        int colon = h.indexOf(':');
        return colon >= 0 && colon == h.lastIndexOf(':') ? h.substring(0, colon) : h;
    }

    private static final Pattern IPV4 = Pattern.compile("(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})");
    private static final Pattern IPV6 = Pattern.compile("\\[[0-9a-f:.]+\\]");

    /**
     * Whether {@code name}, from {@link #hostName}, can only mean this machine: localhost, a name under .localhost,
     * or a loopback address. Never looked up in DNS, which is what a rebinding attacker controls.
     */
    static boolean isLoopbackName(String name) {
        String n = name.endsWith(".") ? name.substring(0, name.length() - 1) : name;
        if (n.equals("localhost") || n.endsWith(".localhost")) return true;
        Matcher m = IPV4.matcher(n);
        if (m.matches()) {
            for (int i = 1; i <= 4; i++) if (Integer.parseInt(m.group(i)) > 255) return false;
            return m.group(1).equals("127");
        }
        if (!IPV6.matcher(n).matches()) return false;
        try {
            // A literal address, which getByName parses without a lookup.
            return InetAddress.getByName(n.substring(1, n.length() - 1)).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }

    private boolean originAllowed(String origin) {
        if (config.allowedOrigins().contains(origin)) return true;
        if (!loopbackOnly) return false;
        try {
            String host = new URI(origin).getHost();
            return host != null && Set.of("localhost", "127.0.0.1", "[::1]", "::1").contains(host.toLowerCase(Locale.ROOT));
        } catch (URISyntaxException e) {
            return false;
        }
    }

    // =================================================================== tool calls (McpServer.Observer)

    @Override
    public Object started(String tool) {
        inFlight.incrementAndGet();
        return System.nanoTime();
    }

    @Override
    public void ended(Object token, String tool, Object id, Map<String, Object> report) {
        long nanos = System.nanoTime() - (Long) token;
        Map<String, Object> e = ServeLog.callEvent(tool, id, report);
        String outcome = (String) e.get("outcome");
        calls.computeIfAbsent(label("tool", tool) + "," + label("outcome", outcome), k -> new LongAdder()).increment();
        callNanos.computeIfAbsent(label("tool", tool), k -> new LongAdder()).add(nanos);
        callCount.computeIfAbsent(label("tool", tool), k -> new LongAdder()).increment();
        if (e.get("steps") instanceof Number n) steps.computeIfAbsent(label("tool", tool), k -> new LongAdder()).add(n.longValue());
        e.put("ms", nanos / 1_000_000);
        log.call(e);
        // Last, so that once no call is in flight, each one is counted and logged.
        inFlight.decrementAndGet();
    }

    // =================================================================== metrics

    /** The counters in the Prometheus text exposition format, each family sorted by its labels. */
    String metrics() {
        StringBuilder sb = new StringBuilder();
        family(sb, "alang_info", "gauge", "The version served.", Map.of(label("version", Main.VERSION), 1L));
        family(sb, "alang_http_requests_total", "counter", "HTTP requests by status.", prefixed("status", requests));
        family(sb, "alang_tool_calls_total", "counter", "Tool calls by tool and outcome (ok, or the error code).", sums(calls));
        family(sb, "alang_tool_call_steps_total", "counter", "Steps run by tool calls.", sums(steps));
        Map<String, Object> seconds = new TreeMap<>();
        for (Map.Entry<String, LongAdder> e : callNanos.entrySet()) {
            seconds.put(e.getKey(), java.math.BigDecimal.valueOf(e.getValue().sum(), 9).stripTrailingZeros().toPlainString());
        }
        family(sb, "alang_tool_call_seconds_sum", "counter", "Time spent in tool calls, queueing included.", seconds);
        family(sb, "alang_tool_call_seconds_count", "counter", "Tool calls timed.", sums(callCount));
        family(sb, "alang_tool_calls_in_flight", "gauge", "Tool calls waiting or running.", Map.of("", inFlight.get()));
        family(sb, "alang_sessions", "gauge", "Open MCP sessions.", Map.of("", (long) sessions.size()));
        return sb.toString();
    }

    private static Map<String, Object> sums(Map<String, LongAdder> m) {
        Map<String, Object> out = new TreeMap<>();
        for (Map.Entry<String, LongAdder> e : m.entrySet()) out.put(e.getKey(), e.getValue().sum());
        return out;
    }

    private static Map<String, Object> prefixed(String name, Map<String, LongAdder> m) {
        Map<String, Object> out = new TreeMap<>();
        for (Map.Entry<String, LongAdder> e : m.entrySet()) out.put(label(name, e.getKey()), e.getValue().sum());
        return out;
    }

    private static void family(StringBuilder sb, String name, String type, String help, Map<String, ?> samples) {
        sb.append("# HELP ").append(name).append(' ').append(help).append('\n');
        sb.append("# TYPE ").append(name).append(' ').append(type).append('\n');
        for (Map.Entry<String, ?> e : new TreeMap<>(samples).entrySet()) {
            sb.append(name);
            if (!e.getKey().isEmpty()) sb.append('{').append(e.getKey()).append('}');
            sb.append(' ').append(e.getValue()).append('\n');
        }
    }

    /** {@code name="value"}, the value escaped as the Prometheus format asks. */
    private static String label(String name, String value) {
        return name + "=\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }

    // =================================================================== helpers

    /** The log of `serve --http` on {@code out}: one JSON object a line, each with the time it was written. */
    static ServeLog jsonLog(PrintStream out) {
        return ServeLog.json(out, () -> Instant.now().toString());
    }

    /** One line of JSON on the log; the server's own events have no text, as the log is not one of text. */
    private void logEvent(Map<String, Object> event) {
        log.log(event, null);
    }

    /**
     * Sends {@code json} with {@code status}. A refusal or JSON-RPC error it carries goes into the request's log
     * {@code entry} (null: a request not logged) too, as {@link #noteError} says.
     */
    private static int respond(HttpExchange ex, Map<String, Object> entry, int status, Map<String, Object> json)
            throws IOException {
        if (entry != null) noteError(entry, json);
        byte[] body = (Json.write(json) + "\n").getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, body.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(body);
        }
        return status;
    }

    private static int notAllowed(HttpExchange ex, Map<String, Object> entry, String allow) throws IOException {
        ex.getResponseHeaders().set("Allow", allow);
        return respond(ex, entry, 405, Json.obj("error", "method not allowed; allowed: " + allow));
    }

    /** The longest "reason" logged whole; a longer one, which can quote what a caller sent, is cut short. */
    static final int MAX_LOGGED_REASON = 200;

    /**
     * Adds to a request's log {@code entry} why it was refused, so that the operator sees what the client was told:
     * the "reason" of an answer {@code {"error": "..."}}, or the "rpc_error" code and the message as "reason" of a
     * JSON-RPC error, which can come with any status.
     */
    static void noteError(Map<String, Object> entry, Map<String, Object> json) {
        Object error = json.get("error");
        String reason = null;
        if (error instanceof String s) {
            reason = s;
        } else if (error instanceof Map<?, ?> e) {
            if (e.get("code") instanceof Number code) entry.put("rpc_error", code);
            if (e.get("message") instanceof String m) reason = m;
        }
        if (reason != null) entry.put("reason", ServeLog.shortened(reason, MAX_LOGGED_REASON));
    }

    /** The address that {@code ex} came from, without its port; null if unknown. */
    private static String client(HttpExchange ex) {
        InetSocketAddress remote = ex.getRemoteAddress();
        if (remote == null) return null;
        InetAddress address = remote.getAddress();
        return address == null ? remote.getHostString() : address.getHostAddress();
    }

    /** The body, or null if it is longer than {@link #MAX_BODY}. */
    private static byte[] readBody(InputStream in) throws IOException {
        byte[] bytes = in.readNBytes(MAX_BODY + 1);
        return bytes.length > MAX_BODY ? null : bytes;
    }

    private static Object parseQuietly(byte[] body) {
        try {
            String text = alang.util.Utf8.decode(body);
            return text == null ? null : Json.parse(text);
        } catch (Json.ParseException e) {
            return null;
        }
    }
}
