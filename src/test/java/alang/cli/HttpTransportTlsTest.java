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
import java.security.*;
import java.security.cert.Certificate;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

/** `alang serve --http --tls-cert FILE --tls-key FILE`: HTTPS, TLS 1.3 or newer, post-quantum where Java has it. */
class HttpTransportTlsTest {
    private static final String PROGRAM = """
        /// Adds two numbers.
        tool fn add(a: i64, b: i64) -> i64 {
            return a + b;
        }
        """;

    private static final String TOKEN = "s3cret-token-0123456789";

    /** A certificate for 127.0.0.1 and localhost and its private key, in PEM, and a trust store holding the certificate. */
    private record Pair(String cert, String key, KeyStore trust) {}

    @TempDir
    static Path dir;

    private static Pair rsa;
    private static Pair rsa2;
    private static Pair ec;
    private static Pair ed25519;

    /**
     * Once per JVM: four keytool runs take about 3 s of CPU, and mutation testing runs this class's tests one
     * at a time, each with its own {@code @BeforeAll}, against every mutant they reach. The keys are held
     * in memory, so a later run does not need the temporary directory they were made in.
     */
    @BeforeAll
    static void makeKeys() throws Exception {
        if (ed25519 != null) return;
        rsa = pair("rsa", "-keyalg", "RSA", "-keysize", "2048");
        rsa2 = pair("rsa2", "-keyalg", "RSA", "-keysize", "2048");
        ec = pair("ec", "-keyalg", "EC", "-groupname", "secp256r1");
        ed25519 = pair("ed25519", "-keyalg", "Ed25519");
    }

    /** A self-signed certificate and its key, made with the JDK's keytool, so no private key is kept in the repository. */
    private static Pair pair(String name, String... keyArgs) throws Exception {
        Path store = dir.resolve(name + ".p12");
        char[] password = "changeit".toCharArray();
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
            "-genkeypair", "-alias", "server", "-keystore", store.toString(), "-storetype", "PKCS12",
            "-storepass", "changeit", "-keypass", "changeit", "-dname", "CN=localhost",
            "-ext", "SAN=ip:127.0.0.1,dns:localhost", "-validity", "2"));
        cmd.addAll(List.of(keyArgs));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "keytool did not finish");
        assertEquals(0, p.exitValue(), output);
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(store)) {
            ks.load(in, password);
        }
        Certificate cert = ks.getCertificate("server");
        KeyStore trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        trust.setCertificateEntry("server", cert);
        return new Pair(pem("CERTIFICATE", cert.getEncoded()), pem("PRIVATE KEY", ks.getKey("server", password).getEncoded()), trust);
    }

    private static String pem(String label, byte[] der) {
        return "-----BEGIN " + label + "-----\n" + Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(der)
            + "\n-----END " + label + "-----\n";
    }

    private static McpServer server() {
        Frontend.Result r = Frontend.compile(new Source("add.al", PROGRAM), Checker.DEFAULT_MAX_STACK);
        assertTrue(r.ok(), () -> r.diags().renderText());
        return new McpServer(r.diags().source(), r.program(), 0, new Watchdog(0), 1, 4);
    }

    /** A client that trusts {@code pair}'s certificate and offers only {@code protocols}. */
    private static HttpClient client(Pair pair, String... protocols) throws Exception {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(pair.trust());
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        HttpClient.Builder b = HttpClient.newBuilder().sslContext(ctx).connectTimeout(Duration.ofSeconds(10));
        if (protocols.length > 0) b.sslParameters(new SSLParameters(null, protocols));
        return b.build();
    }

    /** A client that trusts {@code pair}'s certificate and offers only the key exchanges {@code groups}. */
    /**
     * GET /health over a TLS socket that offers only {@code groups}; returns the status code. A raw socket, not
     * java.net.http.HttpClient: before Java 27 the client ignores the named groups of the SSLParameters it is given.
     */
    private static int healthWithGroups(Pair pair, int port, String... groups) throws Exception {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(pair.trust());
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        try (SSLSocket socket = (SSLSocket) ctx.getSocketFactory().createSocket("127.0.0.1", port)) {
            socket.setSoTimeout(10_000);
            SSLParameters params = socket.getSSLParameters();
            params.setNamedGroups(groups);
            params.setEndpointIdentificationAlgorithm("HTTPS");
            socket.setSSLParameters(params);
            socket.startHandshake();
            OutputStream out = socket.getOutputStream();
            out.write("GET /health HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String status = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII)).readLine();
            assertNotNull(status, "no response");
            return Integer.parseInt(status.split(" ")[1]);
        }
    }

    /** Whether this JDK has the hybrid key exchange X25519MLKEM768 (JEP 527, Java 27). */
    private static boolean javaHasPostQuantumTls() throws Exception {
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, null, null);
        return Arrays.asList(ctx.getSupportedSSLParameters().getNamedGroups()).contains("X25519MLKEM768");
    }

    private static HttpResponse<String> send(HttpClient client, String url, String body, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30));
        b = body == null ? b.GET() : b.POST(HttpRequest.BodyPublishers.ofString(body));
        for (int i = 0; i < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Runs {@code body} against a server on 127.0.0.1 serving HTTPS with {@code pair}; the log is passed on. */
    private interface Body {
        void run(int port, ByteArrayOutputStream log) throws Exception;
    }

    private static void serving(Pair pair, Body body) throws Exception {
        serving(pair, false, body);
    }

    private static void serving(Pair pair, boolean pqOnly, Body body) throws Exception {
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        HttpTransport t = new HttpTransport(server(), new HttpTransport.Config("127.0.0.1", 0, TOKEN, List.of(), pair.cert(),
            pair.key(), pqOnly), HttpTransport.jsonLog(new PrintStream(log, true, StandardCharsets.UTF_8)));
        int port = t.start();
        try {
            body.run(port, log);
        } finally {
            t.stop();
        }
    }

    @Test
    void servesMcpOverTls13() throws Exception {
        serving(rsa, (port, log) -> {
            HttpClient client = client(rsa);
            String base = "https://127.0.0.1:" + port;
            HttpResponse<String> health = send(client, base + "/health", null);
            assertEquals(200, health.statusCode());
            assertEquals("TLSv1.3", health.sslSession().orElseThrow().getProtocol());

            String[] auth = {"Authorization", "Bearer " + TOKEN, "Content-Type", "application/json"};
            HttpResponse<String> init = send(client, base + "/mcp", "{\"jsonrpc\": \"2.0\", \"id\": 1, \"method\": \"initialize\", "
                + "\"params\": {\"protocolVersion\": \"2025-06-18\"}}", auth);
            assertEquals(200, init.statusCode(), init.body());
            String session = init.headers().firstValue("Mcp-Session-Id").orElseThrow();
            List<String> h = new ArrayList<>(List.of(auth));
            h.addAll(List.of("Mcp-Session-Id", session));
            HttpResponse<String> call = send(client, base + "/mcp", "{\"jsonrpc\": \"2.0\", \"id\": 2, \"method\": \"tools/call\", "
                + "\"params\": {\"name\": \"add\", \"arguments\": {\"a\": 2, \"b\": 3}}}", h.toArray(String[]::new));
            assertEquals(200, call.statusCode(), call.body());
            assertTrue(call.body().contains("\"structuredContent\":{\"result\":5}") || call.body().contains("\"result\": 5"),
                call.body());
            assertEquals(401, send(client, base + "/mcp", "{}").statusCode());

            Map<?, ?> listening = (Map<?, ?>) Json.parse(log.toString(StandardCharsets.UTF_8).split("\n")[0]);
            assertEquals("listening", listening.get("event"));
            assertEquals("TLSv1.3", listening.get("tls"));
            boolean pq = javaHasPostQuantumTls();
            assertEquals(pq, listening.get("post_quantum"));
            List<?> groups = (List<?>) listening.get("key_exchange");
            assertTrue(groups.contains("x25519"), groups.toString());
            if (pq) {
                assertEquals("X25519MLKEM768", groups.get(0));
                assertNull(listening.get("warning"));
            } else {
                assertTrue(((String) listening.get("warning")).contains("no post-quantum key exchange"), listening.toString());
            }
        });
    }

    @Test
    void prefersHybridPostQuantumKeyExchange() {
        String[] java21 = {"x25519", "secp256r1", "secp384r1", "secp521r1", "x448", "ffdhe2048"};
        // Without post-quantum groups, the JDK's own defaults, in their order.
        assertArrayEquals(java21, HttpTransport.namedGroups(java21, java21, false));
        assertFalse(HttpTransport.postQuantum(java21));
        assertArrayEquals(new String[0], HttpTransport.namedGroups(java21, java21, true));

        // A Java that enables every hybrid: all of them first, the best one leading, then the classical ones, none twice.
        String[] java27 = {"X25519MLKEM768", "x25519", "secp256r1", "secp384r1", "secp521r1", "x448",
            "SecP256r1MLKEM768", "SecP384r1MLKEM1024", "ffdhe2048"};
        String[] defaults = {"X25519MLKEM768", "x25519", "secp256r1", "secp384r1", "secp521r1", "x448", "ffdhe2048"};
        String[] offered = HttpTransport.namedGroups(java27, defaults, false);
        assertArrayEquals(new String[] {"X25519MLKEM768", "SecP256r1MLKEM768", "SecP384r1MLKEM1024", "x25519", "secp256r1",
            "secp384r1", "secp521r1", "x448", "ffdhe2048"}, offered);
        assertTrue(HttpTransport.postQuantum(offered));
        assertArrayEquals(new String[] {"X25519MLKEM768", "SecP256r1MLKEM768", "SecP384r1MLKEM1024"},
            HttpTransport.namedGroups(java27, defaults, true));

        // As Java 27 enables them by default: X25519MLKEM768 alone.
        String[] java27Default = {"X25519MLKEM768", "x25519", "secp256r1", "secp384r1", "secp521r1", "x448", "ffdhe2048"};
        assertArrayEquals(java27Default, HttpTransport.namedGroups(java27Default, java27Default, false));
        assertArrayEquals(new String[] {"X25519MLKEM768"}, HttpTransport.namedGroups(java27Default, java27Default, true));
    }

    @Test
    void negotiatesPostQuantumWhereJavaHasIt() throws Exception {
        Assumptions.assumeTrue(javaHasPostQuantumTls(), "this Java has no X25519MLKEM768 (it comes with Java 27)");
        serving(rsa, (port, log) -> {
            // A client that offers only the hybrid is served, and so is one that offers only the classical group.
            assertEquals(200, healthWithGroups(rsa, port, "X25519MLKEM768"));
            assertEquals(200, healthWithGroups(rsa, port, "x25519"));
        });
        serving(rsa, true, (port, log) -> {
            assertEquals(200, healthWithGroups(rsa, port, "X25519MLKEM768", "x25519"));
            assertThrows(IOException.class, () -> healthWithGroups(rsa, port, "x25519"));
            Map<?, ?> listening = (Map<?, ?>) Json.parse(log.toString(StandardCharsets.UTF_8).split("\n")[0]);
            // Only the hybrids this Java enables (Java 27: X25519MLKEM768 alone, unless jdk.tls.namedGroups adds others).
            List<?> groups = (List<?>) listening.get("key_exchange");
            assertEquals("X25519MLKEM768", groups.get(0));
            assertTrue(HttpTransport.PQ_GROUPS.containsAll(groups), groups.toString());
            assertEquals(true, listening.get("post_quantum"));
        });
    }

    @Test
    void pqOnlyRefusesToStartOnAJavaWithoutIt() throws Exception {
        Assumptions.assumeFalse(javaHasPostQuantumTls(), "this Java has a post-quantum key exchange");
        ServeLog sink = HttpTransport.jsonLog(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
        String why = assertThrows(IllegalArgumentException.class, () -> new HttpTransport(server(),
            new HttpTransport.Config("127.0.0.1", 0, TOKEN, List.of(), rsa.cert(), rsa.key(), true), sink)).getMessage();
        assertTrue(why.startsWith("--tls-pq-only: this Java"), why);
        assertTrue(why.contains("Java 27"), why);
    }

    @Test
    void servesEcAndEd25519Keys() throws Exception {
        for (Pair pair : List.of(ec, ed25519)) {
            serving(pair, (port, log) -> {
                HttpResponse<String> r = send(client(pair), "https://127.0.0.1:" + port + "/health", null);
                assertEquals(200, r.statusCode());
                assertEquals("TLSv1.3", r.sslSession().orElseThrow().getProtocol());
            });
        }
    }

    @Test
    void refusesOlderTlsAndPlainHttp() throws Exception {
        serving(rsa, (port, log) -> {
            HttpClient tls12 = client(rsa, "TLSv1.2");
            assertThrows(IOException.class, () -> send(tls12, "https://127.0.0.1:" + port + "/health", null));
            HttpClient plain = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
            assertThrows(IOException.class, () -> send(plain, "http://127.0.0.1:" + port + "/health", null));
            // The server is still up for a client that speaks TLS 1.3.
            assertEquals(200, send(client(rsa, "TLSv1.3"), "https://127.0.0.1:" + port + "/health", null).statusCode());
        });
    }

    @Test
    void speaksTls13AndNewerOnly() {
        assertArrayEquals(new String[] {"TLSv1.3"},
            HttpTransport.protocols(new String[] {"TLSv1.3", "TLSv1.2", "TLSv1.1", "TLSv1", "SSLv3", "SSLv2Hello"}));
        // A version a JDK to come may speak is taken; one that only looks like a version is not.
        assertArrayEquals(new String[] {"TLSv1.4", "TLSv1.3", "TLSv2"},
            HttpTransport.protocols(new String[] {"TLSv1.4", "TLSv1.3", "TLSv2", "TLSv1.2", "DTLSv1.3", "TLSv1.3x"}));
    }

    @Test
    void readsAChainWithTextAroundIt() {
        // As `openssl s_client -showcerts` or some CAs write it: notes before each block, intermediates after the leaf.
        String chain = "subject=CN=localhost\n" + rsa.cert() + "\nissuer=CN=intermediate\n" + ec.cert();
        assertNotNull(HttpTransport.tls(chain, rsa.key()));
    }

    private static String refusal(String cert, String key) {
        return assertThrows(IllegalArgumentException.class, () -> HttpTransport.tls(cert, key)).getMessage();
    }

    @Test
    void saysWhyACertificateOrKeyCannotServe() {
        assertTrue(refusal(rsa.cert(), rsa2.key()).contains("is not the private key of the first certificate"));
        assertTrue(refusal(rsa.cert(), ec.key()).contains("not a valid RSA private key"));
        assertTrue(refusal("", rsa.key()).contains("no \"-----BEGIN CERTIFICATE-----\" block"));
        assertTrue(refusal(rsa.key(), rsa.key()).contains("no \"-----BEGIN CERTIFICATE-----\" block"));
        assertTrue(refusal(pem("CERTIFICATE", new byte[] {1, 2, 3}), rsa.key()).startsWith("--tls-cert: not a valid PEM certificate"));
        assertTrue(refusal(rsa.cert(), "").contains("openssl pkey -in KEY -out key.pem"));
        assertTrue(refusal(rsa.cert(), pem("ENCRYPTED PRIVATE KEY", new byte[] {1})).contains("the key is encrypted"));
        assertTrue(refusal(rsa.cert(), pem("RSA PRIVATE KEY", new byte[] {1})).contains("older RSA PRIVATE KEY format"));
        assertTrue(refusal(rsa.cert(), pem("EC PRIVATE KEY", new byte[] {1})).contains("older EC PRIVATE KEY format"));

        ServeLog sink = HttpTransport.jsonLog(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
        assertThrows(IllegalArgumentException.class, () -> new HttpTransport(server(),
            new HttpTransport.Config("127.0.0.1", 0, null, List.of(), rsa.cert(), null), sink));
    }

    @Test
    void warnsOfAPlainTextTokenBeyondThisMachine() throws Exception {
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        HttpTransport t = new HttpTransport(server(), new HttpTransport.Config("0.0.0.0", 0, TOKEN, List.of()),
            HttpTransport.jsonLog(new PrintStream(log, true, StandardCharsets.UTF_8)));
        t.start();
        t.stop();
        Map<?, ?> listening = (Map<?, ?>) Json.parse(log.toString(StandardCharsets.UTF_8).split("\n")[0]);
        assertEquals(false, listening.get("tls"));
        assertTrue(((String) listening.get("warning")).contains("plain text"), listening.toString());
    }

    @Test
    void cliRefusesBadTlsOptions() throws IOException {
        Path prog = dir.resolve("add.al");
        Files.writeString(prog, PROGRAM);
        Path cert = Files.writeString(dir.resolve("cert.pem"), rsa.cert());
        Path key = Files.writeString(dir.resolve("key.pem"), rsa.key());
        Path wrongKey = Files.writeString(dir.resolve("wrong.pem"), rsa2.key());
        String p = prog.toString();
        assertEquals(2, cli("serve", p, "--tls-cert", cert.toString(), "--tls-key", key.toString()));
        assertEquals(2, cli("serve", p, "--http", "0", "--tls-cert", cert.toString()));
        assertEquals(2, cli("serve", p, "--http", "0", "--tls-key", key.toString()));
        assertEquals(2, cli("serve", p, "--http", "0", "--tls-cert", dir.resolve("missing.pem").toString(), "--tls-key", key.toString()));
        assertEquals(2, cli("serve", p, "--http", "0", "--tls-cert", cert.toString(), "--tls-key", wrongKey.toString()));
        assertEquals(2, cli("serve", p, "--tls-pq-only"));
        assertEquals(2, cli("serve", p, "--http", "0", "--tls-pq-only"));
    }

    private static int cli(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        return new Main(new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8),
            new ByteArrayInputStream(new byte[0])).run(args);
    }
}
