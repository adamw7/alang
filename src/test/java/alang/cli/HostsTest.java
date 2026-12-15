package alang.cli;

import static alang.cli.CliRun.run;
import static org.junit.jupiter.api.Assertions.*;

import alang.util.Json;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Host fns from the command line: `--hosts` commands that answer the calls, the calls a report records, `--replay` of
 * them, the failures each becomes, and `fuzz` giving the replies.
 */
class HostsTest {
    @TempDir
    Path dir;

    private Path write(String name, String text) throws IOException {
        Path p = dir.resolve(name);
        Files.writeString(p, text, StandardCharsets.UTF_8);
        return p;
    }

    /**
     * A host command: the class {@code name} compiled from {@code source} into the directory of the hosts file, which
     * the command runs in. Compiled once here rather than run as {@code java Name.java}, which compiles it again on
     * every call: half a second each, paid again for every mutant these tests cover in mutation testing.
     */
    private List<String> command(String name, String source) throws IOException {
        Path file = write(name + ".java", source);
        javax.tools.JavaCompiler javac = javax.tools.ToolProvider.getSystemJavaCompiler();
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        int status = javac.run(null, errors, errors, "-d", dir.toString(), file.toString());
        assertEquals(0, status, errors.toString(StandardCharsets.UTF_8));
        String java = ProcessHandle.current().info().command().orElse("java");
        return List.of(java, "-Xmx64m", "-cp", ".", name);
    }

    private static final String SHOP = """
        /// The price of an item in cents, or Option.None when it is not sold.
        host fn price(sku: str[8]) -> Option<i64>;

        /// The total of the items that are sold.
        tool fn total(skus: list[str[8]; 4]) -> i64 {
            var sum: i64 = 0;
            for s in skus {
                sum += unwrap_or(price(s), 0);
            }
            return sum;
        }

        fn main() {
            print(total(["tea", "cake"]));
        }
        """;

    /**
     * A host command, as a single-file Java program run by this JVM's launcher, so that it runs wherever the tests
     * do: it answers 350 for "tea", fails for "fail", answers a str for "bad" and null for anything else.
     */
    private static final String HOST = """
        public class Host {
            public static void main(String[] args) throws Exception {
                String in = new String(System.in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                if (!in.startsWith("{\\"fn\\": \\"price\\", \\"args\\": {\\"sku\\": ")) {
                    System.err.println("unexpected call " + in);
                    System.exit(4);
                }
                if (in.contains("\\"tea\\"")) System.out.println("350");
                else if (in.contains("\\"fail\\"")) {
                    System.err.println("the price list is down");
                    System.exit(3);
                } else if (in.contains("\\"bad\\"")) System.out.println("\\"cheap\\"");
                else System.out.println("null");
            }
        }
        """;

    private Path program() throws IOException {
        write("hosts.json", Json.write(Json.obj("price", Json.obj("command", command("Host", HOST), "timeout", 60))));
        return write("shop.al", SHOP);
    }

    private static Map<?, ?> report(CliRun r) {
        return (Map<?, ?>) Json.parse(r.out());
    }

    @Test
    void commandsAnswerAndEveryCallIsRecorded() throws IOException {
        Path p = program();
        String hosts = dir.resolve("hosts.json").toString();
        CliRun r = run("call", p.toString(), "total", "{\"skus\": [\"tea\", \"gold\"]}", "--hosts", hosts);
        assertEquals(0, r.code(), r.out() + r.err());
        Map<?, ?> j = report(r);
        assertEquals(List.of("ok", "result", "host_calls", "stdout", "steps"), List.copyOf(j.keySet()));
        assertEquals(350, ((Number) j.get("result")).intValue());
        assertEquals("[{\"fn\": \"price\", \"args\": {\"sku\": \"tea\"}, \"result\": 350}, "
            + "{\"fn\": \"price\", \"args\": {\"sku\": \"gold\"}, \"result\": null}]", Json.write(j.get("host_calls")));

        // The report answers the same calls again, without the command, and gives the same report.
        Path recording = write("recording.json", r.out());
        CliRun again = run("call", p.toString(), "total", "{\"skus\": [\"tea\", \"gold\"]}", "--replay", recording.toString());
        assertEquals(r.out(), again.out());

        // Another call than the one recorded gets no answer.
        CliRun other = run("call", p.toString(), "total", "{\"skus\": [\"cake\"]}", "--replay", recording.toString());
        Map<?, ?> error = (Map<?, ?>) report(other).get("error");
        assertEquals("R0015", error.get("code"));
        assertEquals("host fn `price` failed: call 1 is price({\"sku\": \"cake\"}), but the recording has "
            + "price({\"sku\": \"tea\"})", error.get("message"));

        CliRun main = run("run", p.toString(), "--hosts", hosts);
        assertEquals("350\n", main.out(), main.err());
    }

    @Test
    void aFailingCommandOrABadReplyTraps() throws IOException {
        Path p = program();
        String hosts = dir.resolve("hosts.json").toString();
        Map<?, ?> failed = (Map<?, ?>) report(run("call", p.toString(), "total", "{\"skus\": [\"fail\"]}", "--hosts", hosts))
            .get("error");
        assertEquals("R0015", failed.get("code"));
        // What it wrote on its standard error is the reason (after any notice of the JVM's own).
        String message = (String) failed.get("message");
        assertTrue(message.contains(" Host` exited with status 3: ") && message.endsWith("the price list is down"), message);

        Map<?, ?> bad = report(run("call", p.toString(), "total", "{\"skus\": [\"bad\"]}", "--hosts", hosts));
        assertEquals("host fn `price` replied with JSON that is not Option<i64>: reply: expected an integer",
            ((Map<?, ?>) bad.get("error")).get("message"));
        // The reply is recorded, so that it can be seen.
        assertEquals("[{\"fn\": \"price\", \"args\": {\"sku\": \"bad\"}, \"result\": \"cheap\"}]", Json.write(bad.get("host_calls")));

        // A host fn the file names no command for fails, as does a program run without a host.
        Path other = write("other.json", "{\"stock\": {\"command\": [\"nothing\"]}}");
        Map<?, ?> unnamed = (Map<?, ?>) report(run("call", p.toString(), "total", "{\"skus\": [\"tea\"]}", "--hosts",
            other.toString())).get("error");
        assertEquals("host fn `price` failed: --hosts " + other + " names no command for `price` (nor \"*\")", unnamed.get("message"));
        Map<?, ?> none = (Map<?, ?>) report(run("call", p.toString(), "total", "{\"skus\": [\"tea\"]}")).get("error");
        assertEquals("R0015", none.get("code"));
        assertEquals("[{\"fn\": \"price\", \"args\": {\"sku\": \"tea\"}, \"error\": \"nothing answers host fn `price` here: in a "
            + "test, bind it with `test \\\"...\\\" with price = some_fn { }`; for run, call or serve, pass --hosts FILE or "
            + "--replay FILE\"}]", Json.write(report(run("call", p.toString(), "total", "{\"skus\": [\"tea\"]}")).get("host_calls")));
    }

    @Test
    void aCommandThatNeverReadsLargeArgumentsStillTimesOut() throws IOException {
        // Arguments far past a pipe's buffer (64 KiB on Linux) to a command that sleeps without reading them: writing
        // them blocks until the command is killed, which only its timeout does.
        List<String> sleeper = command("Sleeper", """
            public class Sleeper {
                public static void main(String[] args) throws Exception {
                    Thread.sleep(120_000);
                }
            }
            """);
        Path hosts = write("slow.json", Json.write(Json.obj("slow", Json.obj("command", sleeper, "timeout", 1))));
        Path p = write("slow.al", """
            host fn slow(text: str[300000]) -> i64;

            /// Sends n bytes to the host.
            tool fn send(n: i64) -> i64 {
                var s: str[300000] = "";
                for i in 0..n {
                    push(mut s, 'a');
                }
                return slow(s);
            }
            """);
        // Were the write to hold the call, it would run past the suite's timeout of each test, and fail there.
        Map<?, ?> error = (Map<?, ?>) report(run("call", p.toString(), "send", "{\"n\": 300000}", "--hosts", hosts.toString()))
            .get("error");
        assertEquals("R0015", error.get("code"));
        assertTrue(((String) error.get("message")).endsWith("did not answer within 1 s"), (String) error.get("message"));
    }

    @Test
    void aHostsFileThatIsNotOneIsAUsageError() throws IOException {
        Path p = write("shop.al", SHOP);
        Path empty = write("empty.json", "{}");
        Path noCommand = write("bad.json", "{\"price\": {\"run\": \"x\"}}");
        Path badTimeout = write("timeout.json", "{\"price\": {\"command\": [\"x\"], \"timeout\": 0}}");
        for (Path f : List.of(empty, noCommand, badTimeout)) {
            CliRun r = run("run", p.toString(), "--hosts", f.toString());
            assertEquals(2, r.code(), f + ": " + r.out() + r.err());
            assertTrue(r.err().contains("--hosts " + f), r.err());
        }
        CliRun both = run("run", p.toString(), "--hosts", empty.toString(), "--replay", empty.toString());
        assertEquals(2, both.code());
        assertTrue(both.err().contains("--hosts and --replay cannot be combined"), both.err());
        CliRun notForTests = run("test", p.toString(), "--hosts", empty.toString());
        assertEquals(2, notForTests.code(), notForTests.err());
    }

    @Test
    void aReplayFileThatIsNotOneIsAUsageError() throws IOException {
        Path p = write("shop.al", SHOP);
        Path notJson = write("broken.json", "{\"host_calls\": [");
        Path number = write("number.json", "3");
        Path missing = dir.resolve("missing.json");
        for (Path f : List.of(notJson, number, missing)) {
            CliRun r = run("run", p.toString(), "--replay", f.toString());
            assertEquals(2, r.code(), f + ": " + r.out() + r.err());
            assertTrue(r.err().contains("--replay"), r.err());
        }
        assertTrue(run("run", p.toString(), "--replay", notJson.toString()).err().contains("--replay " + notJson + ": not JSON"));
        assertTrue(run("run", p.toString(), "--replay", number.toString()).err()
            .contains("expected a list of host calls, or a report with \"host_calls\""));
        assertTrue(run("run", p.toString(), "--replay", missing.toString()).err().contains("--replay: cannot read " + missing));
    }

    @Test
    void aReplayTakesABareListOfCallsAndAReportWithoutCallsRecordsNone() throws IOException {
        Path p = write("shop.al", SHOP);
        String calls = "[{\"fn\": \"price\", \"args\": {\"sku\": \"tea\"}, \"result\": 350}]";
        Path report = write("report.json", "{\"ok\": true, \"result\": 350, \"host_calls\": " + calls + "}");
        CliRun r = run("call", p.toString(), "total", "{\"skus\": [\"tea\"]}", "--replay", report.toString());
        assertEquals(0, r.code(), r.out() + r.err());
        assertEquals(350, ((Number) report(r).get("result")).intValue());
        assertEquals(calls, Json.write(report(r).get("host_calls")));

        // The list of calls alone answers them as the whole report does.
        Path list = write("calls.json", calls);
        assertEquals(r.out(), run("call", p.toString(), "total", "{\"skus\": [\"tea\"]}", "--replay", list.toString()).out());

        // A report without "host_calls", such as one of a call that made none, answers nothing.
        Path none = write("none.json", "{\"ok\": true, \"result\": 0}");
        Map<?, ?> error = (Map<?, ?>) report(run("call", p.toString(), "total", "{\"skus\": [\"tea\"]}", "--replay",
            none.toString())).get("error");
        assertEquals("R0015", error.get("code"));
    }

    @Test
    void aRecordedCallWithoutItsReplyAnswersNothing() throws IOException {
        Path p = write("shop.al", SHOP);
        // A reply of null is recorded as one, and replays as one.
        Path nothing = write("null.json", "[{\"fn\": \"price\", \"args\": {\"sku\": \"tea\"}, \"result\": null}]");
        CliRun r = run("call", p.toString(), "total", "{\"skus\": [\"tea\"]}", "--replay", nothing.toString());
        assertEquals("[{\"fn\": \"price\", \"args\": {\"sku\": \"tea\"}, \"result\": null}]", Json.write(report(r).get("host_calls")));
        // A record with no "result", as one whose key is misspelled, does not answer null.
        Path misspelled = write("typo.json", "[{\"fn\": \"price\", \"args\": {\"sku\": \"tea\"}, \"reslt\": 350}]");
        Map<?, ?> error = (Map<?, ?>) report(run("call", p.toString(), "total", "{\"skus\": [\"tea\"]}", "--replay",
            misspelled.toString())).get("error");
        assertEquals("R0015", error.get("code"));
        assertTrue(((String) error.get("message")).contains("call 1 of the recording, price({\"sku\": \"tea\"}), has neither a "
            + "\"result\" nor an \"error\""), error.toString());
    }

    @Test
    void fuzzRepliesWithEveryValueOfTheResultType() throws IOException {
        Path p = write("shop.al", SHOP);
        CliRun r = run("fuzz", p.toString(), "--json");
        assertEquals(1, r.code(), r.out());
        Map<?, ?> tool = (Map<?, ?>) ((List<?>) report(r).get("entries")).get(0);
        Map<?, ?> trap = (Map<?, ?>) ((List<?>) tool.get("traps")).get(0);
        assertEquals("R0001", trap.get("code"));
        // Prices the fuzzer chose added up past the largest i64, or below the smallest.
        List<?> calls = (List<?>) trap.get("host_calls");
        String last = Json.write(((Map<?, ?>) calls.get(calls.size() - 1)).get("result"));
        assertTrue(Set.of("9223372036854775807", "-9223372036854775808").contains(last), last);
    }

    @Test
    void aReplyThatBreaksTheHostFnsEnsuresIsTheHostsFault() throws IOException {
        Path p = write("shop.al", SHOP.replace("host fn price(sku: str[8]) -> Option<i64>;", """
            host fn price(sku: str[8]) -> Option<i64>
                ensures unwrap_or(result, 0) >= 0 and unwrap_or(result, 0) < 1000000;"""));
        CliRun r = run("fuzz", p.toString());
        assertEquals(0, r.code(), r.out());
    }

    /** A host that holds a key: it gives it to api_key, and fetch answers "authorized" only when it gets it back. */
    private static final String VAULT = """
        public class Vault {
            public static void main(String[] args) throws Exception {
                String in = new String(System.in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                if (in.startsWith("{\\"fn\\": \\"api_key\\"")) System.out.println("\\"sk-live-1234\\"");
                else if (in.startsWith("{\\"fn\\": \\"pin\\"")) System.out.println("\\"sk-live-1234\\"");
                else if (in.contains("\\"sk-live-1234\\"")) System.out.println("\\"authorized\\"");
                else System.out.println("\\"denied\\"");
            }
        }
        """;

    @Test
    void aSecretReachesTheHostButNoReport() throws IOException {
        Path hosts = write("vault.json", Json.write(Json.obj("*", Json.obj("command", command("Vault", VAULT), "timeout", 60))));
        Path p = write("page.al", """
            /// The key of the service.
            host fn api_key() -> Secret<str[16]>;
            /// A page, fetched with the key.
            host fn fetch(url: str[16], key: Secret<str[16]>) -> str[16];
            /// A number the host keeps secret.
            host fn pin() -> Secret<u8>;

            /// Fetches a page.
            tool fn page(url: str[16]) -> str[16] {
                return fetch(url, api_key());
            }

            /// Asks for the pin.
            tool fn ask() -> bool {
                let p: Secret<u8> = pin();
                return true;
            }
            """);
        CliRun r = run("call", p.toString(), "page", "{\"url\": \"/a\"}", "--hosts", hosts.toString());
        assertEquals(0, r.code(), r.out() + r.err());
        // The host got the key: its answer says so. The report never shows it.
        assertEquals("authorized", report(r).get("result"));
        assertFalse(r.out().contains("sk-live"), r.out());
        assertEquals("[{\"fn\": \"api_key\", \"args\": {}, \"result\": {\"secret\": \"redacted\"}}, {\"fn\": \"fetch\", "
            + "\"args\": {\"url\": \"/a\", \"key\": {\"secret\": \"redacted\"}}, \"result\": \"authorized\"}]",
            Json.write(report(r).get("host_calls")));

        // A replay matches a redacted argument with any value, and answers a redacted reply with a secret holding nothing.
        Path recording = write("page.json", r.out());
        assertEquals(r.out(), run("call", p.toString(), "page", "{\"url\": \"/a\"}", "--replay", recording.toString()).out());
        Map<?, ?> other = (Map<?, ?>) report(run("call", p.toString(), "page", "{\"url\": \"/b\"}", "--replay",
            recording.toString())).get("error");
        assertEquals("host fn `fetch` failed: call 2 is fetch({\"url\": \"/b\", \"key\": {\"secret\": \"redacted\"}}), but the "
            + "recording has fetch({\"url\": \"/a\", \"key\": {\"secret\": \"redacted\"}})", other.get("message"));

        // A reply that does not fit a secret's type is not quoted, in the trap or the record: it may be the secret.
        CliRun bad = run("call", p.toString(), "ask", "{}", "--hosts", hosts.toString());
        assertFalse(bad.out().contains("sk-live"), bad.out());
        assertEquals("host fn `pin` replied with JSON that is not Secret<u8>: reply: not the JSON of u8 (the value is secret)",
            ((Map<?, ?>) report(bad).get("error")).get("message"));
        assertEquals("[{\"fn\": \"pin\", \"args\": {}, \"result\": {\"secret\": \"redacted\"}}]",
            Json.write(report(bad).get("host_calls")));
    }

    /**
     * A careless host: it prints one key bare, not as the JSON of a str, and on a call it cannot serve writes the whole
     * request, key included, to its standard error. The sk-live-5678 of a call without a secret is no secret.
     */
    private static final String LEAKY = """
        public class Leaky {
            public static void main(String[] args) throws Exception {
                String in = new String(System.in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                if (in.startsWith("{\\"fn\\": \\"bare_key\\"")) System.out.println("sk-live-1234");
                else if (in.startsWith("{\\"fn\\": \\"api_key\\"")) System.out.println("\\"sk-live-1234\\"");
                else if (in.startsWith("{\\"fn\\": \\"note\\"")) System.out.println("sk-live-5678");
                else {
                    System.err.println("bad request: " + in);
                    System.exit(2);
                }
            }
        }
        """;

    @Test
    void aFailingCallThatHoldsASecretQuotesNothingTheHostSentOrGot() throws IOException {
        Path hosts = write("leaky.json", Json.write(Json.obj("*", Json.obj("command", command("Leaky", LEAKY), "timeout", 60))));
        Path p = write("leaky.al", """
            host fn bare_key() -> Secret<str[16]>;
            host fn api_key() -> Secret<str[16]>;
            host fn fetch(url: str[16], key: Secret<str[16]>) -> str[16];
            host fn note() -> str[16];

            /// Reads the key.
            tool fn read_key() -> bool {
                let k: Secret<str[16]> = bare_key();
                return true;
            }

            /// Fetches a page with the key.
            tool fn page(url: str[16]) -> str[16] {
                return fetch(url, api_key());
            }

            /// Reads a note.
            tool fn read_note() -> str[16] {
                return note();
            }
            """);
        String withheld = "(its output is not shown, as the call holds a secret: run the command by hand to see it)";
        // A reply that is not JSON, to a host fn whose result is a secret: it may be the secret, bare.
        CliRun bare = run("call", p.toString(), "read_key", "{}", "--hosts", hosts.toString());
        assertFalse(bare.out().contains("sk-live"), bare.out());
        String message = (String) ((Map<?, ?>) report(bare).get("error")).get("message");
        assertTrue(message.startsWith("host fn `bare_key` failed: `") && message.endsWith("` replied with text that is not JSON "
            + withheld), message);
        // A standard error that repeats the request, a secret argument included.
        CliRun echoed = run("call", p.toString(), "page", "{\"url\": \"/a\"}", "--hosts", hosts.toString());
        assertFalse(echoed.out().contains("sk-live"), echoed.out());
        message = (String) ((Map<?, ?>) report(echoed).get("error")).get("message");
        assertTrue(message.startsWith("host fn `fetch` failed: `") && message.endsWith("` exited with status 2 " + withheld), message);
        // A call that holds no secret still says what the command wrote, so that it can be put right.
        CliRun plain = run("call", p.toString(), "read_note", "{}", "--hosts", hosts.toString());
        assertTrue(plain.out().contains("replied with text that is not JSON (") && plain.out().contains("sk-live-5678"), plain.out());

        // serve keeps the command's output from its callers anyway, and from its log too where a secret may be in it.
        String session = Json.write(Json.obj("jsonrpc", "2.0", "id", 1, "method", "initialize", "params",
            Json.obj("protocolVersion", "2025-06-18"))) + "\n"
            + Json.write(Json.obj("jsonrpc", "2.0", "id", 2, "method", "tools/call", "params",
                Json.obj("name", "read_key", "arguments", Json.obj()))) + "\n"
            + Json.write(Json.obj("jsonrpc", "2.0", "id", 3, "method", "tools/call", "params",
                Json.obj("name", "page", "arguments", Json.obj("url", "/a")))) + "\n";
        CliRun r = CliRun.withInput(session, "serve", p.toString(), "--hosts", hosts.toString());
        String served = r.out();
        String log = r.err();
        assertTrue(served.contains("host fn `bare_key` failed: the host command replied with text that is not JSON"), served);
        assertTrue(log.contains("replied with text that is not JSON " + withheld), log);
        assertTrue(log.contains("exited with status 2 " + withheld), log);
        assertFalse(served.contains("sk-live") || log.contains("sk-live"), served + log);
    }
}
