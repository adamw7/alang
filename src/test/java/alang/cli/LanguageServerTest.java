package alang.cli;

import static org.junit.jupiter.api.Assertions.*;

import alang.util.Json;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** `alang lsp`: diagnostics, definitions, references, renames, symbols and hovers over LSP. */
class LanguageServerTest {
    private static final String PROGRAM = """
        /// Pays someone.
        host fn pay(to: str[64], cents: i64) -> bool;

        struct Bill {
            to: str[64],
            cents: i64,
        }

        fn settle(b: Bill) -> bool {
            return pay(b.to, b.cents);
        }

        /// Pays each bill.
        tool fn pay_all(bills: list[Bill; 8]) -> i64 uses pay {
            var n: i64 = 0;
            for b in bills {
                if settle(b) {
                    n += 1;
                }
            }
            return n;
        }
        """;

    @TempDir
    Path dir;

    /** Runs the server on these messages, then shutdown and exit; returns its exit code and each message it sent. */
    private record Session(int code, List<Map<?, ?>> sent) {
        Map<?, ?> reply(int id) {
            for (Map<?, ?> m : sent) {
                if (m.get("id") instanceof Number n && n.intValue() == id) return m;
            }
            throw new AssertionError("no reply to request " + id + " in " + sent);
        }

        List<Map<?, ?>> notifications(String method) {
            List<Map<?, ?>> out = new ArrayList<>();
            for (Map<?, ?> m : sent) {
                if (method.equals(m.get("method"))) out.add(m);
            }
            return out;
        }
    }

    private static Session serve(List<Object> messages) throws IOException {
        ByteArrayOutputStream input = new ByteArrayOutputStream();
        List<Object> all = new ArrayList<>();
        all.add(Json.obj("jsonrpc", "2.0", "id", 0, "method", "initialize", "params", Json.obj("capabilities", Json.obj())));
        all.add(Json.obj("jsonrpc", "2.0", "method", "initialized", "params", Json.obj()));
        all.addAll(messages);
        all.add(Json.obj("jsonrpc", "2.0", "id", 999, "method", "shutdown"));
        all.add(Json.obj("jsonrpc", "2.0", "method", "exit"));
        for (Object m : all) {
            byte[] body = Json.write(m).getBytes(StandardCharsets.UTF_8);
            input.write(("Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            input.write(body);
        }
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        int code = new LanguageServer(new ByteArrayInputStream(input.toByteArray()), output).run();
        List<Map<?, ?>> sent = new ArrayList<>();
        byte[] bytes = output.toByteArray();
        int i = 0;
        while (i < bytes.length) {
            int end = indexOf(bytes, "\r\n\r\n".getBytes(StandardCharsets.US_ASCII), i);
            String header = new String(bytes, i, end - i, StandardCharsets.US_ASCII);
            int length = Integer.parseInt(header.replaceAll("(?s).*Content-Length: *(\\d+).*", "$1"));
            sent.add((Map<?, ?>) Json.parse(new String(bytes, end + 4, length, StandardCharsets.UTF_8)));
            i = end + 4 + length;
        }
        return new Session(code, sent);
    }

    private static int indexOf(byte[] a, byte[] b, int from) {
        outer:
        for (int i = from; i + b.length <= a.length; i++) {
            for (int j = 0; j < b.length; j++) {
                if (a[i + j] != b[j]) continue outer;
            }
            return i;
        }
        throw new AssertionError("no header end");
    }

    private Object open(String uri, String text) {
        return Json.obj("jsonrpc", "2.0", "method", "textDocument/didOpen", "params",
            Json.obj("textDocument", Json.obj("uri", uri, "languageId", "alang", "version", 1, "text", text)));
    }

    private static Object request(int id, String method, String uri, int line, int character, Object... extra) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("textDocument", Json.obj("uri", uri));
        params.put("position", Json.obj("line", line, "character", character));
        for (int k = 0; k < extra.length; k += 2) params.put((String) extra[k], extra[k + 1]);
        return Json.obj("jsonrpc", "2.0", "id", id, "method", method, "params", params);
    }

    private String uri(String name) {
        return dir.resolve(name).toUri().toString();
    }

    /** The (line, character) of each range in these locations or edits. */
    private static List<String> starts(Object locations) {
        List<String> out = new ArrayList<>();
        for (Object o : (List<?>) locations) {
            Map<?, ?> start = (Map<?, ?>) ((Map<?, ?>) ((Map<?, ?>) o).get("range")).get("start");
            out.add(start.get("line") + ":" + start.get("character"));
        }
        Collections.sort(out);
        return out;
    }

    @Test
    void findsDefinitionsReferencesAndRenames() throws IOException {
        String u = uri("bills.al");
        Session s = serve(List.of(
            open(u, PROGRAM),
            request(1, "textDocument/definition", u, 16, 13),                              // settle(b)
            request(2, "textDocument/references", u, 8, 3, "context", Json.obj("includeDeclaration", true)),
            request(3, "textDocument/definition", u, 9, 24),                               // b.cents
            request(4, "textDocument/rename", u, 15, 8, "newName", "bill"),                // for b in bills
            request(5, "textDocument/hover", u, 9, 12),                                    // pay(
            request(6, "textDocument/references", u, 1, 8, "context", Json.obj("includeDeclaration", false)),
            request(7, "textDocument/rename", u, 8, 3, "newName", "while")));
        assertEquals(0, s.code());

        Map<?, ?> init = (Map<?, ?>) s.reply(0).get("result");
        assertEquals(true, ((Map<?, ?>) init.get("capabilities")).get("definitionProvider"));
        List<Map<?, ?>> diags = s.notifications("textDocument/publishDiagnostics");
        assertFalse(diags.isEmpty());
        assertEquals(List.of(), ((Map<?, ?>) diags.get(0).get("params")).get("diagnostics"));

        Map<?, ?> def = (Map<?, ?>) s.reply(1).get("result");
        assertEquals(u, def.get("uri"));
        assertEquals(List.of("8:3"), starts(List.of(def)));
        assertEquals(List.of("16:11", "8:3"), starts(s.reply(2).get("result")));
        assertEquals(List.of("5:4"), starts(List.of(s.reply(3).get("result"))));

        Map<?, ?> changes = (Map<?, ?>) ((Map<?, ?>) s.reply(4).get("result")).get("changes");
        List<?> edits = (List<?>) changes.get(u);
        assertEquals(List.of("15:8", "16:18"), starts(edits));
        for (Object e : edits) assertEquals("bill", ((Map<?, ?>) e).get("newText"));

        String hover = (String) ((Map<?, ?>) ((Map<?, ?>) s.reply(5).get("result")).get("contents")).get("value");
        assertTrue(hover.contains("host fn pay(to: str[64], cents: i64) -> bool"), hover);
        assertTrue(hover.contains("Pays someone."), hover);

        // The `uses pay` clause names it too.
        assertEquals(List.of("13:50", "9:11"), starts(s.reply(6).get("result")));
        assertNotNull(s.reply(7).get("error"), "a keyword is no name");
    }

    @Test
    void publishesDiagnosticsAndListsSymbols() throws IOException {
        String u = uri("bad.al");
        Session s = serve(List.of(
            open(u, "fn main() {\n    let x: i64 = \"no\";\n}\n"),
            open(uri("ok.al"), PROGRAM),
            Json.obj("jsonrpc", "2.0", "id", 1, "method", "textDocument/documentSymbol", "params",
                Json.obj("textDocument", Json.obj("uri", uri("ok.al"))))));
        Map<?, ?> first = (Map<?, ?>) s.notifications("textDocument/publishDiagnostics").get(0).get("params");
        assertEquals(u, first.get("uri"));
        List<?> diags = (List<?>) first.get("diagnostics");
        assertEquals(1, diags.size());
        Map<?, ?> d = (Map<?, ?>) diags.get(0);
        assertEquals("E0201", d.get("code"));
        assertEquals(List.of("1:17"), starts(List.of(d)));

        List<String> names = new ArrayList<>();
        Map<String, List<String>> children = new HashMap<>();
        for (Object o : (List<?>) s.reply(1).get("result")) {
            Map<?, ?> sym = (Map<?, ?>) o;
            names.add((String) sym.get("name"));
            List<String> kids = new ArrayList<>();
            if (sym.get("children") instanceof List<?> l) {
                for (Object c : l) kids.add((String) ((Map<?, ?>) c).get("name"));
            }
            children.put((String) sym.get("name"), kids);
        }
        assertEquals(List.of("pay", "Bill", "settle", "pay_all"), names);
        assertEquals(List.of("to", "cents"), children.get("Bill"));
    }

    @Test
    void findsNamesAcrossImports() throws IOException {
        Files.writeString(dir.resolve("lib.al"), """
            /// Twice n.
            fn double(n: i64) -> i64 {
                return n * 2;
            }
            """);
        String u = uri("main.al");
        Session s = serve(List.of(
            open(u, "import \"lib.al\";\n\nfn main() {\n    print(double(2));\n}\n"),
            request(1, "textDocument/definition", u, 3, 11),
            request(2, "textDocument/rename", u, 3, 11, "newName", "twice")));
        Map<?, ?> def = (Map<?, ?>) s.reply(1).get("result");
        assertEquals(uri("lib.al"), def.get("uri"));
        assertEquals(List.of("1:3"), starts(List.of(def)));
        Map<?, ?> changes = (Map<?, ?>) ((Map<?, ?>) s.reply(2).get("result")).get("changes");
        assertEquals(Set.of(u, uri("lib.al")), changes.keySet());
    }

    @Test
    void findsTheFunctionsOfAnInterface() throws IOException {
        String u = uri("priced.al");
        Session s = serve(List.of(
            open(u, """
                interface Priced {
                    fn cost(x: Self) -> i64;
                }

                fn item_cost(x: i64) -> i64 {
                    return x;
                }

                impl Priced for i64 {
                    cost = item_cost;
                }

                fn total<T: Priced>(xs: list[T; _]) -> i64 {
                    var s: i64 = 0;
                    for x in xs {
                        s += cost(x);
                    }
                    return s;
                }

                fn main() {
                    print(total([1, 2]), cost(3));
                }
                """),
            request(1, "textDocument/references", u, 15, 14, "context", Json.obj("includeDeclaration", true)),
            request(2, "textDocument/references", u, 12, 13, "context", Json.obj("includeDeclaration", true)),
            request(3, "textDocument/definition", u, 9, 13),
            request(4, "textDocument/hover", u, 8, 6)));
        assertEquals(List.of(), ((Map<?, ?>) s.notifications("textDocument/publishDiagnostics").get(0).get("params")).get("diagnostics"));
        assertEquals(List.of("15:13", "1:7", "21:25", "9:4"), starts(s.reply(1).get("result")));
        assertEquals(List.of("0:10", "12:12", "8:5"), starts(s.reply(2).get("result")));
        assertEquals(List.of("4:3"), starts(List.of(s.reply(3).get("result"))));
        String hover = (String) ((Map<?, ?>) ((Map<?, ?>) s.reply(4).get("result")).get("contents")).get("value");
        assertTrue(hover.contains("fn cost(x: Self) -> i64;"), hover);
    }

    @Test
    void exitsWithOneWithoutShutdown() throws IOException {
        byte[] body = "{\"jsonrpc\": \"2.0\", \"method\": \"exit\"}".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream input = new ByteArrayOutputStream();
        input.write(("Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        input.write(body);
        assertEquals(1, new LanguageServer(new ByteArrayInputStream(input.toByteArray()), new ByteArrayOutputStream()).run());
    }
}
