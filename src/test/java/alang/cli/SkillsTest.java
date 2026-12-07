package alang.cli;

import static org.junit.jupiter.api.Assertions.*;

import alang.check.Checker;
import alang.diag.Source;
import alang.util.Json;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** `alang serve --skills`: Agent Skills served by the MCP Skills extension, beside the tools. */
class SkillsTest {
    private static Path write(Path file, String text) throws IOException {
        return write(file, text.getBytes(StandardCharsets.UTF_8));
    }

    private static Path write(Path file, byte[] bytes) throws IOException {
        Files.createDirectories(file.getParent());
        return Files.write(file, bytes);
    }

    private static String skillMd(String name, String description) {
        return "---\nname: " + name + "\ndescription: " + description + "\n---\n# " + name + "\n";
    }

    private static String digest(byte[] bytes) throws Exception {
        return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static Skills load(Path... dirs) throws Skills.InvalidException {
        List<String> list = new ArrayList<>();
        for (Path d : dirs) list.add(d.toString());
        return Skills.load(list);
    }

    /** The message loading {@code dirs} fails with. */
    private static String refused(Path... dirs) {
        return assertThrows(Skills.InvalidException.class, () -> load(dirs)).getMessage();
    }

    /** A tree of skills: a skill at the top, one under a prefix, and files no skill holds or that are hidden. */
    private static Path tree(Path dir) throws IOException {
        write(dir.resolve("bill-splitting/SKILL.md"), """
            ---
            name: bill-splitting
            description: >
              Split a bill between friends
              with split_bill.
            license: Apache-2.0
            metadata:
              version: "1.0"
            ---
            # Splitting bills

            Fill in [the receipt](templates/receipt.md).
            """);
        write(dir.resolve("bill-splitting/templates/receipt.md"), "# Receipt\n");
        write(dir.resolve("bill-splitting/templates/logo.png"), new byte[] {(byte) 0x89, 'P', 'N', 'G', 0, (byte) 0xFF});
        write(dir.resolve("bill-splitting/.notes"), "hidden\n");
        write(dir.resolve("bill-splitting/.git/HEAD"), "ref\n");
        write(dir.resolve("acme/refunds/SKILL.md"), skillMd("refunds", "\"Refunds: the policy\""));
        write(dir.resolve("README.md"), "in no skill\n");
        return dir;
    }

    @Test
    void aTreeOfSkills(@TempDir Path dir) throws Exception {
        Skills s = load(tree(dir));
        assertEquals(2, s.count());
        byte[] md = Files.readAllBytes(dir.resolve("bill-splitting/SKILL.md"));
        byte[] png = Files.readAllBytes(dir.resolve("bill-splitting/templates/logo.png"));
        byte[] receipt = Files.readAllBytes(dir.resolve("bill-splitting/templates/receipt.md"));
        byte[] refunds = Files.readAllBytes(dir.resolve("acme/refunds/SKILL.md"));
        assertEquals(Json.parse("""
            [{"uri": "skill://acme/refunds/SKILL.md", "frontmatter": {"name": "refunds", "description": "Refunds: the policy"},
              "resources": [{"uri": "skill://acme/refunds/SKILL.md", "digest": "%s", "size": %d}]},
             {"uri": "skill://bill-splitting/SKILL.md",
              "frontmatter": {"name": "bill-splitting", "description": "Split a bill between friends with split_bill.\\n",
                "license": "Apache-2.0", "metadata": {"version": "1.0"}},
              "resources": [{"uri": "skill://bill-splitting/SKILL.md", "digest": "%s", "size": %d},
                {"uri": "skill://bill-splitting/templates/logo.png", "digest": "%s", "size": 6},
                {"uri": "skill://bill-splitting/templates/receipt.md", "digest": "%s", "size": %d}]}]
            """.formatted(digest(refunds), refunds.length, digest(md), md.length, digest(png), digest(receipt), receipt.length)),
            Json.parse(Json.write(s.list())));
        assertEquals(Json.write(s.list().get(1)), Json.write(s.get("skill://bill-splitting/SKILL.md")));
        assertNull(s.get("skill://bill-splitting/templates/receipt.md"));
        assertNull(s.get("skill://acme/SKILL.md"));

        assertEquals(Json.parse("""
            [{"uri": "skill://acme/refunds/SKILL.md", "name": "refunds", "description": "Refunds: the policy", "mimeType": "text/markdown", "size": %d},
             {"uri": "skill://bill-splitting/SKILL.md", "name": "bill-splitting", "description": "Split a bill between friends with split_bill.\\n",
              "mimeType": "text/markdown", "size": %d},
             {"uri": "skill://bill-splitting/templates/logo.png", "name": "logo.png", "mimeType": "image/png", "size": 6},
             {"uri": "skill://bill-splitting/templates/receipt.md", "name": "receipt.md", "mimeType": "text/markdown", "size": 10}]
            """.formatted(refunds.length, md.length)), Json.parse(Json.write(s.resources())));

        assertEquals(Json.obj("uri", "skill://bill-splitting/templates/receipt.md", "mimeType", "text/markdown", "text", "# Receipt\n"),
            s.read("skill://bill-splitting/templates/receipt.md"));
        assertEquals(Json.obj("uri", "skill://bill-splitting/templates/logo.png", "mimeType", "image/png", "blob", "iVBORwD/"),
            s.read("skill://bill-splitting/templates/logo.png"));
        assertNull(s.read("skill://bill-splitting/.notes"));
        assertNull(s.read("skill://README.md"));

        assertEquals(Json.parse("""
            [{"uri": "skill://bill-splitting/SKILL.md", "name": "bill-splitting", "description": "Split a bill between friends with split_bill.\\n",
              "mimeType": "text/markdown", "size": %d},
             {"uri": "skill://bill-splitting/templates", "name": "templates", "mimeType": "inode/directory"}]
            """.formatted(md.length)), Json.parse(Json.write(s.directory("skill://bill-splitting"))));
        assertEquals(Json.parse("[{\"uri\": \"skill://acme/refunds\", \"name\": \"refunds\", \"mimeType\": \"inode/directory\"}]"),
            Json.parse(Json.write(s.directory("skill://acme"))));
        assertNull(s.directory("skill://bill-splitting/SKILL.md"));
        assertNull(s.directory("skill://bill-splitting/templates/"));
        assertNull(s.directory("skill://"));
    }

    /** A directory that holds a SKILL.md is one skill, served under its own name. */
    @Test
    void aSkillOnItsOwn(@TempDir Path dir) throws Exception {
        Path skill = dir.resolve("refunds");
        write(skill.resolve("SKILL.md"), skillMd("refunds", "Refunds."));
        write(skill.resolve("examples/my notes.md"), "é\n");
        Skills s = load(skill);
        assertEquals(Set.of("skill://refunds/SKILL.md"), s.uris());
        assertEquals("skill://refunds/examples/my%20notes.md", ((Map<?, ?>) s.directory("skill://refunds/examples").get(0)).get("uri"));
        assertEquals("my notes.md", ((Map<?, ?>) s.directory("skill://refunds/examples").get(0)).get("name"));
        assertNotNull(s.read("skill://refunds/examples/my%20notes.md"));
    }

    /** A `%` in a name is the file's own: encoded in the URI, and named as it is, not read as an escape. */
    @Test
    void aPercentInAName(@TempDir Path dir) throws Exception {
        Path skill = dir.resolve("refunds");
        write(skill.resolve("SKILL.md"), skillMd("refunds", "Refunds."));
        write(skill.resolve("50% off.md"), "a\n");
        write(skill.resolve("100%25.md"), "b\n");
        write(skill.resolve("50%/x.md"), "c\n");
        Skills s = load(skill);
        Map<String, String> names = new TreeMap<>();
        for (Object o : s.directory("skill://refunds")) names.put((String) ((Map<?, ?>) o).get("uri"), (String) ((Map<?, ?>) o).get("name"));
        assertEquals(Map.of("skill://refunds/100%2525.md", "100%25.md", "skill://refunds/50%25", "50%",
            "skill://refunds/50%25%20off.md", "50% off.md", "skill://refunds/SKILL.md", "refunds"), names);
        assertEquals("a\n", s.read("skill://refunds/50%25%20off.md").get("text"));
        assertEquals("b\n", s.read("skill://refunds/100%2525.md").get("text"));
        assertEquals("x.md", ((Map<?, ?>) s.directory("skill://refunds/50%25").get(0)).get("name"));
    }

    /** A skill inside another is a skill of its own, and its files are the outer one's too. */
    @Test
    void nestedSkills(@TempDir Path dir) throws Exception {
        write(dir.resolve("outer/SKILL.md"), skillMd("outer", "Outer."));
        write(dir.resolve("outer/inner/SKILL.md"), skillMd("inner", "Inner."));
        write(dir.resolve("outer/inner/notes.md"), "notes\n");
        Skills s = load(dir);
        List<?> outer = (List<?>) s.get("skill://outer/SKILL.md").get("resources");
        List<?> inner = (List<?>) s.get("skill://outer/inner/SKILL.md").get("resources");
        assertEquals(3, outer.size());
        assertEquals(2, inner.size());
        assertEquals(Json.write(inner), Json.write(outer.subList(1, 3)));
    }

    @Test
    void skillsAHostWouldRefuseAreRefused(@TempDir Path dir) throws Exception {
        write(dir.resolve("a/refunds/SKILL.md"), skillMd("refund", "Refunds."));
        assertTrue(refused(dir.resolve("a")).endsWith("SKILL.md: the name `refund` must be the skill's directory's name, `refunds`"));
        write(dir.resolve("b/Refunds/SKILL.md"), skillMd("Refunds", "Refunds."));
        assertTrue(refused(dir.resolve("b")).contains("must be 1 to 64 lowercase letters, digits and hyphens"));
        write(dir.resolve("c/refunds/SKILL.md"), "---\nname: refunds\n---\n");
        assertTrue(refused(dir.resolve("c")).contains("needs a `description`"));
        write(dir.resolve("d/refunds/SKILL.md"), skillMd("refunds", "x".repeat(1025)));
        assertTrue(refused(dir.resolve("d")).contains("the description has 1025 characters; it may have at most 1024"));
        write(dir.resolve("e/refunds/SKILL.md"), "# Refunds\n");
        assertTrue(refused(dir.resolve("e")).contains("SKILL.md:1: a SKILL.md must begin with YAML frontmatter"));
        write(dir.resolve("f/refunds/SKILL.md"), "---\nname: refunds\ndescription: Use when: asked\n---\n");
        assertTrue(refused(dir.resolve("f")).contains("SKILL.md:3: a plain value cannot hold `: `"));
        write(dir.resolve("g/refunds/SKILL.md"), new byte[] {'-', '-', '-', '\n', (byte) 0xC3, '\n'});
        assertTrue(refused(dir.resolve("g")).endsWith("a SKILL.md must be UTF-8 text"));
        write(dir.resolve("h/refunds/SKILL.md"), skillMd("refunds", "Refunds."));
        for (int i = 0; i < Skills.MAX_FILES; i++) write(dir.resolve("h/refunds/f" + i + ".txt"), "");
        assertTrue(refused(dir.resolve("h")).contains("has 513 files; a skill may have at most 512"));
        assertTrue(refused(dir.resolve("missing")).endsWith("missing is not a directory"));
        // The same skill from two directories.
        write(dir.resolve("i/refunds/SKILL.md"), skillMd("refunds", "Refunds."));
        assertTrue(refused(dir.resolve("i"), dir.resolve("i/refunds")).startsWith("skill://refunds/SKILL.md is served twice"));
    }

    /** Only what is under the directory is served: a link could reach anything. */
    @Test
    void aLinkIsRefused(@TempDir Path dir) throws Exception {
        write(dir.resolve("s/refunds/SKILL.md"), skillMd("refunds", "Refunds."));
        Path secret = write(dir.resolve("secret.txt"), "secret\n");
        try {
            Files.createSymbolicLink(dir.resolve("s/refunds/notes.txt"), secret);
        } catch (UnsupportedOperationException | IOException | SecurityException e) {
            Assumptions.assumeTrue(false, "no symbolic links here: " + e);
        }
        assertTrue(refused(dir.resolve("s")).contains("notes.txt is a symbolic link"));
    }

    @Test
    void aWatcherServesSkillsOnceTheySettle(@TempDir Path dir) throws Exception {
        write(dir.resolve("refunds/SKILL.md"), skillMd("refunds", "Refunds."));
        Skills first = load(dir);
        Skills.Watcher w = new Skills.Watcher(List.of(dir.toString()));
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        McpServer.Log ps = ServeLog.text(new PrintStream(log, true, StandardCharsets.UTF_8));
        assertNull(w.poll(first, ps));
        write(dir.resolve("refunds/notes.md"), "notes\n");
        assertNull(w.poll(first, ps));  // changed: served once the next poll agrees
        Skills second = w.poll(first, ps);
        assertNotNull(second);
        assertNotNull(second.read("skill://refunds/notes.md"));
        write(dir.resolve("refunds/SKILL.md"), "broken\n");
        assertNull(w.poll(second, ps));
        assertNull(w.poll(second, ps));
        String text = log.toString(StandardCharsets.UTF_8);
        assertEquals(1, text.split("still serving the skills loaded before", -1).length - 1, text);
    }

    /** Each example skill: the program and the tool it is for, and the host calls its examples need answered. */
    private record ExampleSkill(String program, String tool, java.util.function.Function<Map<?, ?>, List<Object>> hostCalls) {}

    private static final Map<String, ExampleSkill> EXAMPLE_SKILLS = Map.of(
        "summarizing-expenses", new ExampleSkill("expenses.al", "summarize", args -> List.of()),
        "ordering-tasks", new ExampleSkill("task_scheduler.al", "schedule", args -> List.of()),
        // The key webhook.al's tests use.
        "verifying-webhooks", new ExampleSkill("webhook.al", "verify",
            args -> List.of(Map.of("fn", "signing_key", "args", Map.of(), "result", "whsec_test"))),
        // The price list of examples/orders_host.py: one call per line, in order.
        "quoting-orders", new ExampleSkill("orders.al", "quote", args -> {
            Map<String, Long> prices = Map.of("tea", 350L, "cake", 420L, "teapot", 9900L);
            List<Object> calls = new ArrayList<>();
            for (Object line : (List<?>) args.get("lines")) {
                Object sku = ((Map<?, ?>) line).get("sku");
                Map<String, Object> call = new LinkedHashMap<>();
                call.put("fn", "price");
                call.put("args", Map.of("sku", sku));
                call.put("result", prices.get(sku));
                calls.add(call);
            }
            return calls;
        }));

    /** The example skills load, and name the tool they are for. */
    @Test
    void theExampleSkills() throws Exception {
        Skills s = load(alang.Harness.ROOT.resolve("examples/skills"));
        Set<String> uris = new TreeSet<>();
        for (String name : EXAMPLE_SKILLS.keySet()) uris.add("skill://" + name + "/SKILL.md");
        assertEquals(uris, new TreeSet<>(s.uris()));
        for (var e : EXAMPLE_SKILLS.entrySet()) {
            Map<?, ?> fm = (Map<?, ?>) s.get("skill://" + e.getKey() + "/SKILL.md").get("frontmatter");
            String program = "examples/" + e.getValue().program();
            assertTrue(((String) fm.get("description")).contains(e.getValue().tool() + " tool of " + program), e.getKey());
            assertTrue(Files.exists(alang.Harness.ROOT.resolve(program)), program);
            assertNotNull(s.read("skill://" + e.getKey() + "/examples/request.md"), e.getKey());
        }
    }

    /** A request in a skill's examples: a JSON block, then what the tool gives or the error it fails with. */
    private static final java.util.regex.Pattern EXAMPLE = java.util.regex.Pattern.compile(
        "```json\\n(.*?)\\n```\\s*\\n(gives|fails with) `([^`]*)`", java.util.regex.Pattern.DOTALL);

    /**
     * What each example skill says a request gives is what calling its tool gives: the examples an agent learns
     * from cannot drift from the tool. Host fns are answered as the examples say they were.
     */
    @Test
    void theExampleSkillsShowWhatTheirToolsGive(@TempDir Path dir) throws Exception {
        for (var e : EXAMPLE_SKILLS.entrySet()) {
            Path examples = alang.Harness.ROOT.resolve("examples/skills/" + e.getKey() + "/examples/request.md");
            Path program = alang.Harness.ROOT.resolve("examples/" + e.getValue().program());
            java.util.regex.Matcher m = EXAMPLE.matcher(Files.readString(examples, StandardCharsets.UTF_8));
            int seen = 0;
            while (m.find()) {
                seen++;
                String args = m.group(1);
                Path replay = write(dir.resolve(e.getKey() + "-" + seen + ".json"), Json.write(
                    Map.of("host_calls", e.getValue().hostCalls().apply((Map<?, ?>) Json.parse(args)))));
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                new Main(new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(OutputStream.nullOutputStream()))
                    .run(new String[] {"call", program.toString(), e.getValue().tool(), args, "--replay", replay.toString()});
                String report = out.toString(StandardCharsets.UTF_8);
                Map<?, ?> r = (Map<?, ?>) Json.parse(report);
                String where = e.getKey() + ", example " + seen + ": " + report;
                Object expected = Json.parse(m.group(3));
                if (m.group(2).equals("gives")) {
                    assertEquals(true, r.get("ok"), where);
                    assertEquals(expected, r.get("result"), where);
                } else {
                    assertEquals(false, r.get("ok"), where);
                    Map<?, ?> error = (Map<?, ?>) r.get("error");
                    for (var field : ((Map<?, ?>) expected).entrySet()) assertEquals(field.getValue(), error.get(field.getKey()), where);
                }
            }
            assertTrue(seen > 0, e.getKey() + " shows no requests");
        }
    }

    // ---------------------------------------------------------------- the built-in skill

    /**
     * The built-in skill is AGENTS.md under its frontmatter, with the files AGENTS.md and SPEC.md link to, byte for
     * byte as in the repository but for links to AGENTS.md, which point at SKILL.md, so that each relative link in
     * a file of the skill resolves to a file of the skill.
     */
    @Test
    void theBuiltInSkill() throws Exception {
        Skills s = Skills.load(List.of(), true);
        assertEquals(Set.of("skill://alang/SKILL.md"), s.uris());
        Map<?, ?> fm = (Map<?, ?>) s.get("skill://alang/SKILL.md").get("frontmatter");
        assertEquals("alang", fm.get("name"));
        assertTrue(((String) fm.get("description")).startsWith("Write, check, test, debug and serve programs in ALang"), fm.toString());
        String agents = Files.readString(alang.Harness.ROOT.resolve("AGENTS.md"));
        assertEquals(Skills.BUILTIN_FRONTMATTER + agents, s.read("skill://alang/SKILL.md").get("text"));
        Set<String> files = new TreeSet<>();
        for (Map.Entry<String, String> f : Skills.BUILTIN_FILES) {
            files.add("skill://alang/" + f.getKey());
            if (f.getKey().equals("SKILL.md")) continue;
            String text = Files.readString(alang.Harness.ROOT.resolve(f.getKey()));
            if (f.getKey().endsWith(".md")) text = text.replace(Skills.AGENTS_LINK, Skills.SKILL_LINK);
            assertEquals(text, s.read("skill://alang/" + f.getKey()).get("text"), f.getKey());
        }
        assertEquals(files, new TreeSet<>(((List<?>) s.get("skill://alang/SKILL.md").get("resources")).stream()
            .map(r -> (String) ((Map<?, ?>) r).get("uri")).toList()));
        java.util.regex.Matcher link = java.util.regex.Pattern.compile("\\]\\(([a-z][A-Za-z0-9/._-]*\\.(?:md|al))(?:#[a-z0-9-]*)?\\)").matcher(agents);
        int links = 0;
        while (link.find()) {
            assertNotNull(s.read("skill://alang/" + link.group(1)), "AGENTS.md links to " + link.group(1) + ", which the skill does not hold");
            links++;
        }
        assertTrue(links >= 3, "links: " + links);
        // Every relative link in a served file, from where that file is served, names a file of the skill.
        java.util.regex.Matcher relative = java.util.regex.Pattern.compile("\\]\\(((?:\\.\\./)*[A-Za-z][A-Za-z0-9/_-]*\\.(?:md|al|g4|json))(?:#[^)]*)?\\)").matcher("");
        int relativeLinks = 0;
        for (Map.Entry<String, String> f : Skills.BUILTIN_FILES) {
            if (!f.getKey().endsWith(".md")) continue;
            relative.reset((String) s.read("skill://alang/" + f.getKey()).get("text"));
            while (relative.find()) {
                if (relative.group(1).matches("[a-z]+:.*")) continue;
                String target = java.nio.file.Path.of(f.getKey()).resolveSibling(relative.group(1)).normalize().toString().replace('\\', '/');
                assertNotNull(s.read("skill://alang/" + target), f.getKey() + " links to " + relative.group(1) + ", which the skill does not hold");
                relativeLinks++;
            }
        }
        assertTrue(relativeLinks >= 10, "relative links: " + relativeLinks);
        String spec = Files.readString(alang.Harness.ROOT.resolve("docs/SPEC.md"));
        assertTrue(spec.contains("```yaml\n" + Skills.BUILTIN_FRONTMATTER + "```\n"), "SPEC.md §10 shows the built-in skill's frontmatter as it is");
    }

    /** Beside the built-in skill, the skills of a directory are served too, but none may take its place. */
    @Test
    void theBuiltInSkillBesideOthers(@TempDir Path dir) throws Exception {
        write(dir.resolve("refunds/SKILL.md"), skillMd("refunds", "Refunds."));
        Skills s = Skills.load(List.of(dir.toString()), true);
        assertEquals(Set.of("skill://alang/SKILL.md", "skill://refunds/SKILL.md"), s.uris());

        write(dir.resolve("alang/SKILL.md"), skillMd("alang", "Mine."));
        String why = assertThrows(Skills.InvalidException.class, () -> Skills.load(List.of(dir.toString()), true)).getMessage();
        assertTrue(why.contains("would be served at skill://alang/SKILL.md, under skill://alang, the built-in skill's place")
            && why.contains("--no-alang-skill"), why);
        assertEquals(Set.of("skill://alang/SKILL.md", "skill://refunds/SKILL.md"), load(dir).uris());

        // A watcher of directories keeps the built-in skill in each catalogue.
        Skills.Watcher w = new Skills.Watcher(List.of(dir.resolve("refunds").toString()), true);
        McpServer.Log log = ServeLog.text(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
        Skills first = Skills.load(List.of(dir.resolve("refunds").toString()), true);
        write(dir.resolve("refunds/notes.md"), "notes\n");
        assertNull(w.poll(first, log));
        Skills second = w.poll(first, log);
        assertNotNull(second);
        assertEquals(Set.of("skill://alang/SKILL.md", "skill://refunds/SKILL.md"), second.uris());
    }

    // ---------------------------------------------------------------- over MCP

    private static final String PROGRAM = """
        /// Greets.
        tool fn hello(name: str[8]) {
            print("hello ", name);
        }
        """;

    /** The answers of a server for PROGRAM, serving {@code skills} if not null, to {@code input}. */
    private static List<Map<?, ?>> serve(Skills skills, String input) throws IOException {
        Frontend.Result r = Frontend.compile(new Source("hello.al", PROGRAM), Checker.DEFAULT_MAX_STACK);
        assertTrue(r.ok());
        McpServer server = new McpServer(r.diags().source(), r.program(), 1000, new Watchdog(0), 1);
        if (skills != null) server.skills(skills);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        server.serve(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), new PrintStream(out, false, StandardCharsets.UTF_8));
        List<Map<?, ?>> answers = new ArrayList<>();
        for (String line : out.toString(StandardCharsets.UTF_8).split("\n")) answers.add((Map<?, ?>) Json.parse(line));
        return answers;
    }

    private static String request(int id, String method, String params) {
        return "{\"jsonrpc\": \"2.0\", \"id\": " + id + ", \"method\": \"" + method + "\", \"params\": " + params + "}\n";
    }

    @Test
    void theExtensionOverMcp(@TempDir Path dir) throws Exception {
        Skills skills = load(tree(dir));
        List<Map<?, ?>> a = serve(skills,
            request(1, "initialize", "{\"protocolVersion\": \"2025-11-25\"}")
            + request(2, "skills/list", "{\"_meta\": {\"io.modelcontextprotocol/protocolVersion\": \"2026-07-28\", "
                + "\"io.modelcontextprotocol/clientCapabilities\": {}}}")
            + request(3, "skills/get", "{\"uri\": \"skill://acme/refunds/SKILL.md\"}")
            + request(4, "resources/list", "{}")
            + request(5, "resources/read", "{\"uri\": \"skill://bill-splitting/templates/receipt.md\"}")
            + request(6, "resources/directory/read", "{\"uri\": \"skill://bill-splitting/templates\"}")
            + request(7, "resources/templates/list", "{}")
            + request(8, "skills/get", "{\"uri\": \"skill://bill-splitting/templates/receipt.md\"}")
            + request(9, "resources/read", "{\"uri\": \"skill://nothing.md\"}")
            + request(10, "resources/directory/read", "{\"uri\": \"skill://bill-splitting/SKILL.md\"}")
            + request(11, "skills/get", "{}"));
        Map<?, ?> init = (Map<?, ?>) a.get(0).get("result");
        assertEquals(Json.parse("""
            {"tools": {"listChanged": false}, "resources": {"listChanged": false},
             "extensions": {"io.modelcontextprotocol/tasks": {}, "io.modelcontextprotocol/skills": {"directoryRead": true}}}
            """), init.get("capabilities"));
        assertEquals(McpServer.INSTRUCTIONS + McpServer.SKILL_INSTRUCTIONS
            + "skill://acme/refunds/SKILL.md, skill://bill-splitting/SKILL.md.", init.get("instructions"));
        Map<?, ?> list = (Map<?, ?>) a.get(1).get("result");
        assertEquals(List.of("resultType", "skills", "ttlMs", "cacheScope", "_meta"), new ArrayList<>(list.keySet()));
        assertEquals(Json.parse(Json.write(Json.obj(McpServer.SERVER_INFO, McpServer.serverInfo()))), list.get("_meta"));
        assertEquals("complete", list.get("resultType"));
        assertEquals(Json.parse(Json.write(skills.list())), list.get("skills"));
        assertEquals("private", list.get("cacheScope"));
        assertEquals(java.math.BigInteger.valueOf(McpServer.SKILLS_TTL_MILLIS), list.get("ttlMs"));
        assertEquals(Json.parse(Json.write(skills.get("skill://acme/refunds/SKILL.md"))), ((Map<?, ?>) a.get(2).get("result")).get("skill"));
        assertEquals(Json.parse(Json.write(skills.resources())), ((Map<?, ?>) a.get(3).get("result")).get("resources"));
        assertEquals(Json.parse("[{\"uri\": \"skill://bill-splitting/templates/receipt.md\", \"mimeType\": \"text/markdown\", \"text\": \"# Receipt\\n\"}]"),
            ((Map<?, ?>) a.get(4).get("result")).get("contents"));
        assertEquals(2, ((List<?>) ((Map<?, ?>) a.get(5).get("result")).get("resources")).size());
        assertEquals(List.of(), ((Map<?, ?>) a.get(6).get("result")).get("resourceTemplates"));
        for (int i = 7; i <= 10; i++) {
            assertEquals(java.math.BigInteger.valueOf(McpServer.INVALID_PARAMS), ((Map<?, ?>) a.get(i).get("error")).get("code"), Json.write(a.get(i)));
        }
        assertEquals("unknown skill: skill://bill-splitting/templates/receipt.md", ((Map<?, ?>) a.get(7).get("error")).get("message"));
        assertEquals("skills/get needs params with a \"uri\" string", ((Map<?, ?>) a.get(10).get("error")).get("message"));
    }

    /** A server without --skills has no resources, and says nothing of skills. */
    @Test
    void withoutSkills() throws Exception {
        List<Map<?, ?>> a = serve(null, request(1, "initialize", "{}") + request(2, "skills/list", "{}")
            + request(3, "resources/list", "{}"));
        Map<?, ?> init = (Map<?, ?>) a.get(0).get("result");
        assertEquals(Json.parse("{\"tools\": {\"listChanged\": false}, \"extensions\": {\"io.modelcontextprotocol/tasks\": {}}}"),
            init.get("capabilities"));
        assertEquals(McpServer.INSTRUCTIONS, init.get("instructions"));
        for (int i = 1; i <= 2; i++) {
            assertEquals(java.math.BigInteger.valueOf(McpServer.METHOD_NOT_FOUND), ((Map<?, ?>) a.get(i).get("error")).get("code"));
        }
    }
}
