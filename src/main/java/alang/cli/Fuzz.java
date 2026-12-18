package alang.cli;

import alang.ast.Ast.*;
import alang.diag.*;
import alang.interp.*;
import alang.types.*;
import alang.util.Json;
import java.math.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.IntFunction;

/**
 * `alang fuzz`: calls every `tool fn`, and a `fn main(input: str[N])`, with arguments at the limits of
 * their types and `requires` clauses: empty and full strs of many shapes (distinct words, separators,
 * numbers, lines), empty and full lists, the smallest and largest numbers. A trap in such a call is a
 * trap the program's callers can hit with input the tool says it accepts; only the entry point's own
 * precondition is left out, which the caller breaks. So is a tool's result that JSON cannot hold (a NaN, an
 * infinity, a str that is not UTF-8), which `alang call` and `serve` refuse with `bad_result`.
 *
 * Then it is guided by coverage: each input that ran a statement no call before it had run is kept, and up to
 * {@link #MAX_CALLS} more calls try small changes of those ({@link FuzzInputs#mutate}). Each trap found is reported with
 * the smallest input found that still traps at the same place ({@link FuzzInputs#shrink}). A seeded generator makes the
 * changes, so the calls are the same on every run.
 */
final class Fuzz {
    private Fuzz() {}

    /** The most calls per entry point and phase, and the most values tried for one parameter. */
    static final int MAX_CALLS = 200;
    /** The most calls spent shrinking one trap's input. */
    static final int MAX_SHRINK_CALLS = 400;
    private static final int MAX_VALUES = 24;

    /**
     * A trap, and the arguments of the first call that hit it (for main: its input, as a JSON string), with the calls
     * of host fns it made and the replies the fuzzer gave them (empty for a program without host fns).
     */
    record Finding(Trap trap, Object input, List<Object> hostCalls) {}

    /**
     * A tool's result that JSON cannot hold, which `alang call` reports as `bad_result` with {@code message}
     * ("result: the f64 value inf has no JSON representation; ..."), and the arguments of the first call that
     * returned one there, with its calls of host fns.
     */
    record BadResult(String message, Object input, List<Object> hostCalls) {}

    /** An entry point that was called: a tool, or main with its input. */
    record Entry(String name, boolean tool, int calls, List<Finding> findings, List<BadResult> badResults) {}

    static List<Entry> run(Program program, Source src, long maxSteps) {
        List<Entry> out = new ArrayList<>();
        List<String> words = FuzzInputs.dictionary(program.files);
        for (FnDecl f : program.itemsOf(FnDecl.class)) if (f.tool) out.add(tool(f, program, src, maxSteps, words));
        FnDecl main = program.function("main");
        if (main != null && !main.paramVars.isEmpty()) out.add(main(main, src, maxSteps, words));
        return out;
    }

    private static Entry tool(FnDecl f, Program program, Source src, long maxSteps, List<String> words) {
        ToolFuzz run = new ToolFuzz(f, program, src, maxSteps, words);
        int calls = run.sweep() + run.guided();
        run.shrinkFindings();
        return new Entry(f.name, true, calls, run.findings, run.badResults);
    }

    /** The fuzzing of one tool: the values it tries, the calls made so far, and what they found. */
    private static final class ToolFuzz {
        final FnDecl f;
        final Source src;
        final long maxSteps;
        final List<String> words;
        /** The JSON schema of each parameter, by name. */
        final Map<String, Object> props;
        /** The values tried for each parameter, the plainest first. */
        final List<List<Object>> values = new ArrayList<>();
        /** The plainest arguments: those of the first example the tests give, else each parameter's first value. */
        final Map<String, Object> base = new LinkedHashMap<>();
        /** The values each host fn the tool may ask can answer with. */
        final Map<String, List<Object>> replies = new HashMap<>();
        /** The most replies of any host fn: how many times each set of arguments can be called. */
        int variants = 1;
        /** The trap places and bad-result places reported. */
        final Set<String> seen = new LinkedHashSet<>();
        final List<Finding> findings = new ArrayList<>();
        /** The call that found each of {@link #findings}. */
        final List<Call> found = new ArrayList<>();
        final List<BadResult> badResults = new ArrayList<>();
        /** Each call made, as its arguments' JSON and its reply. */
        final Set<String> done = new LinkedHashSet<>();
        /** The statements the calls have run. */
        final Set<Span> reached = new HashSet<>();
        /** The calls that ran new code, which the guided phase changes. */
        final List<Call> corpus = new ArrayList<>();
        /** Every call that ran. */
        final List<Call> tried = new ArrayList<>();

        ToolFuzz(FnDecl f, Program program, Source src, long maxSteps, List<String> words) {
            this.f = f;
            this.src = src;
            this.maxSteps = maxSteps;
            this.words = words;
            props = map(ToolDefinitions.inputSchema(f).get("properties"));
            List<Object> examples = ToolExamples.of(f, program, src, maxSteps);
            Map<String, Object> example = examples.isEmpty() ? Map.of() : map(examples.get(0));
            for (int i = 0; i < f.paramVars.size(); i++) {
                String name = f.paramVars.get(i).name;
                List<Object> vs = values(f.paramVars.get(i).type, map(props.get(name)));
                values.add(vs);
                // A parameter with a default is plainest left out, as a caller would; one call per value still sets it.
                if (example.containsKey(name)) base.put(name, example.get(name));
                else if (f.defaults.get(i) == null) base.put(name, vs.get(0));
            }
            // The host fns the tool may ask answer with values of their result types: the first of each in the calls
            // over the arguments, then, in up to MAX_CALLS more, each value in turn with each of those arguments, as a
            // host may reply anything of its type.
            for (FnDecl h : ToolDefinitions.hostFns(f)) {
                List<Object> vs = h.ret instanceof Type.Void ? List.of() : values(h.ret, JsonValues.schema(h.ret));
                replies.put(h.name, vs);
                variants = Math.max(variants, vs.size());
            }
        }

        /**
         * The plainest call, then one parameter at a time over its values, the others as in the plainest call; then
         * those arguments with the other replies of the host fns. Each phase makes at most MAX_CALLS calls; returns
         * how many were made.
         */
        int sweep() {
            List<Map<String, Object>> argSets = new ArrayList<>();
            argSets.add(base);
            for (int i = 0; i < f.paramVars.size(); i++) {
                for (Object v : values.get(i)) {
                    Map<String, Object> args = new LinkedHashMap<>(base);
                    args.put(f.paramVars.get(i).name, v);
                    argSets.add(args);
                }
            }
            List<Call> calls = new ArrayList<>();
            for (Map<String, Object> args : argSets) calls.add(new Call(args, 0));
            List<Call> replyCalls = new ArrayList<>();
            for (int k = 1; k < variants; k++) {
                for (Map<String, Object> args : argSets) replyCalls.add(new Call(args, k));
            }
            int made = 0;
            for (List<Call> pass : List.of(calls, replyCalls)) {
                int inPass = 0;
                for (Call c : pass) {
                    if (inPass == MAX_CALLS) break;
                    if (makeNew(c)) inPass++;
                }
                made += inPass;
            }
            return made;
        }

        /**
         * Guided by coverage: small changes of the arguments that ran new code, one parameter (or reply) at a time,
         * in up to MAX_CALLS calls; returns how many were made.
         */
        int guided() {
            if (f.paramVars.isEmpty()) return 0;
            if (corpus.isEmpty()) corpus.add(new Call(base, 0));
            Seeded rnd = new Seeded(f.name.hashCode() * 31L + 7);
            int made = 0;
            for (int tries = 0; made < MAX_CALLS && tries < 4 * MAX_CALLS; tries++) {
                // Mostly from what ran new code; else from any call made, as a condition of several parts runs nothing
                // new until all of them hold. One to three changes at once.
                Call from = rnd.nextInt(3) > 0 || tried.isEmpty() ? corpus.get(rnd.nextInt(corpus.size()))
                    : tried.get(rnd.nextInt(tried.size()));
                @SuppressWarnings("unchecked")
                Map<String, Object> args = (Map<String, Object>) FuzzInputs.copy(from.args());
                for (int m = 1 + rnd.nextInt(3); m > 0; m--) {
                    int i = rnd.nextInt(f.paramVars.size());
                    String name = f.paramVars.get(i).name;
                    Object cur = args.containsKey(name) ? args.get(name) : values.get(i).get(0);
                    args.put(name, FuzzInputs.mutate(f.paramVars.get(i).type, cur, map(props.get(name)), rnd, words));
                }
                int reply = variants > 1 && rnd.nextInt(4) == 0 ? rnd.nextInt(variants) : from.reply();
                if (makeNew(new Call(args, reply))) made++;
            }
            return made;
        }

        /** Makes call {@code c} unless it was made already; returns whether it was made. */
        private boolean makeNew(Call c) {
            if (!done.add(Json.write(c.args()) + " " + c.reply())) return false;
            make(c);
            return true;
        }

        /** Makes call {@code c}: a trap or a bad result not seen before is a finding, and new code run joins the corpus. */
        private void make(Call c) {
            Made in = callTool(f, c.args(), src, maxSteps, fuzzHost(replies, c.reply()), reached);
            if (in == null) return;
            Trap t = in.trap();
            if (t != null && !ownPrecondition(t, f) && !hostsFault(t, f) && seen.add(key(t))) {
                findings.add(new Finding(t, c.args(), in.interp().hostCalls()));
                found.add(c);
            }
            // One report per place in the result: an inf and a NaN in the same field are the same fix.
            if (in.badResult() != null && seen.add("bad_result " + in.badResult().where())) {
                badResults.add(new BadResult(in.badResult().message(), c.args(), in.interp().hostCalls()));
            }
            if (in.novel()) corpus.add(c);
            tried.add(c);
        }

        /** Replaces each finding's arguments by the smallest found that still trap at the same place. */
        void shrinkFindings() {
            for (int k = 0; k < findings.size(); k++) {
                Call c = found.get(k);
                Host host = fuzzHost(replies, c.reply());
                Map<String, Object> args = smallest(c, key(findings.get(k).trap()), host);
                if (!args.equals(c.args())) {
                    Made in = callTool(f, args, src, maxSteps, host, null);
                    findings.set(k, new Finding(in.trap(), args, in.interp().hostCalls()));
                }
            }
        }

        /** The arguments of {@code c} with each made as small as it can be while the call still traps at {@code where}. */
        private Map<String, Object> smallest(Call c, String where, Host host) {
            int[] budget = {MAX_SHRINK_CALLS};
            Map<String, Object> args = new LinkedHashMap<>(c.args());
            for (int i = 0; i < f.paramVars.size() && budget[0] > 0; i++) {
                String name = f.paramVars.get(i).name;
                if (!args.containsKey(name)) continue;
                Map<String, Object> at = args;
                Object best = FuzzInputs.shrink(f.paramVars.get(i).type, args.get(name), map(props.get(name)), x -> {
                    Map<String, Object> a = new LinkedHashMap<>(at);
                    a.put(name, x);
                    Made in = callTool(f, a, src, maxSteps, host, null);
                    return in != null && in.trap() != null && key(in.trap()).equals(where);
                }, budget);
                args = new LinkedHashMap<>(args);
                args.put(name, best);
            }
            return args;
        }
    }

    /** The arguments of a call of a tool, and which of each host fn's replies it gets. */
    private record Call(Map<String, Object> args, int reply) {}

    /** A host that answers each call of a host fn with value {@code k} of those of its result type (cycling). */
    private static Host fuzzHost(Map<String, List<Object>> replies, int k) {
        return (name, args) -> {
            List<Object> vs = replies.getOrDefault(name, List.of());
            return vs.isEmpty() ? null : vs.get(k % vs.size());
        };
    }

    /**
     * A reply broke the `ensures` of the host fn that got it, or did not fit its type: the host's fault, which the
     * program states it rules out, not the program's.
     */
    private static boolean hostsFault(Trap t, FnDecl tool) {
        if (t.code == Code.R0016) return true;
        if (t.code != Code.R0007) return false;
        for (FnDecl h : ToolDefinitions.hostFns(tool)) {
            for (Expr e : h.ensures) if (e.span.equals(t.span)) return true;
        }
        return false;
    }

    private static Entry main(FnDecl main, Source src, long maxSteps, List<String> words) {
        Type type = main.paramVars.get(0).type;
        Set<String> seen = new LinkedHashSet<>();
        List<Finding> findings = new ArrayList<>();
        List<String> inputs;
        if (type instanceof Type.Str s) {
            inputs = texts(s.cap(), 0);
        } else {
            // fn main(input: Config): the input is JSON, so values of the type, as a tool's arguments.
            inputs = new ArrayList<>();
            for (Object v : values(type, JsonValues.schema(type))) inputs.add(Json.write(v));
        }
        Map<String, List<Object>> replies = new HashMap<>();
        for (FnDecl h : ToolDefinitions.hostFns(main)) {
            replies.put(h.name, h.ret instanceof Type.Void ? List.of() : values(h.ret, JsonValues.schema(h.ret)));
        }
        Set<Span> reached = new HashSet<>();
        Set<String> done = new HashSet<>();
        List<String> corpus = new ArrayList<>();
        List<String> tried = new ArrayList<>();
        List<String> found = new ArrayList<>();
        int n = 0;
        java.util.function.Consumer<String> make = input -> {
            Run r = runMain(main, input, src, maxSteps, fuzzHost(replies, 0), reached);
            Trap t = r.trap();
            if (t != null && !ownPrecondition(t, main) && !hostsFault(t, main) && seen.add(key(t))) {
                findings.add(new Finding(t, input, r.interp().hostCalls()));
                found.add(input);
            }
            if (r.novel()) corpus.add(input);
            tried.add(input);
        };
        for (String input : inputs) {
            if (n == MAX_CALLS) break;
            if (!done.add(input)) continue;
            n++;
            make.accept(input);
        }
        // A text input is guided by coverage too, and each trap's input shrunk (a JSON one is swept only).
        if (type instanceof Type.Str s) {
            if (corpus.isEmpty()) corpus.add("");
            Seeded rnd = new Seeded(0x6d61696eL);
            Map<String, Object> schema = Map.of("maxLength", (long) s.cap());
            int made = 0;
            for (int tries = 0; made < MAX_CALLS && tries < 4 * MAX_CALLS; tries++) {
                String input = rnd.nextInt(3) > 0 ? corpus.get(rnd.nextInt(corpus.size())) : tried.get(rnd.nextInt(tried.size()));
                for (int m = 1 + rnd.nextInt(3); m > 0; m--) input = (String) FuzzInputs.mutate(type, input, schema, rnd, words);
                if (!done.add(input)) continue;
                made++;
                make.accept(input);
            }
            n += made;
            for (int k = 0; k < findings.size(); k++) {
                String where = key(findings.get(k).trap());
                Host host = fuzzHost(replies, 0);
                String best = (String) FuzzInputs.shrink(type, found.get(k), schema, x -> {
                    Trap t = runMain(main, (String) x, src, maxSteps, host, null).trap();
                    return t != null && key(t).equals(where);
                }, new int[] {MAX_SHRINK_CALLS});
                if (!best.equals(found.get(k))) {
                    Run r = runMain(main, best, src, maxSteps, host, null);
                    findings.set(k, new Finding(r.trap(), best, r.interp().hostCalls()));
                }
            }
        }
        return new Entry("main", false, n, findings, List.of());
    }

    /** A run of main: its interpreter, its trap or null, and whether it ran a statement no run before it had. */
    private record Run(Interpreter interp, Trap trap, boolean novel) {}

    private static Run runMain(FnDecl main, String input, Source src, long maxSteps, Host host, Set<Span> reached) {
        Interpreter in = new Interpreter(src, new CappedOutput(0), maxSteps);
        in.host(host.approving((name, shown) -> true));
        Reach reach = reached == null ? null : new Reach(reached);
        if (reach != null) in.attach(reach);
        Trap t = null;
        try {
            in.runMain(main, input.getBytes(StandardCharsets.UTF_8));
        } catch (Trap trap) {
            t = trap;
        }
        return new Run(in, t, reach != null && reach.novel);
    }

    /**
     * A call that was made, and its trap or null, and the problem of a result JSON cannot hold or null; {@code novel}
     * when it ran a statement that no call before it had run.
     */
    private record Made(Interpreter interp, Trap trap, Unencodable badResult, boolean novel) {}

    /** Notes the statements a call runs in {@code reached}, the statements every call so far has run. */
    private static final class Reach implements Debugger {
        private final StatementsRun reached;
        boolean novel;

        Reach(Set<Span> reached) {
            this.reached = new StatementsRun(reached);
        }

        @Override
        public void statement(Stmt s, boolean lineStart, Frame top, int depth) {
            if (reached.add(s)) novel = true;
        }
    }

    /**
     * A result JSON cannot hold: the message `alang call` gives, and where in the result, with each index or key
     * as {@code []}, so that one field of every element is one place.
     */
    private record Unencodable(String message, String where) {}

    /**
     * Calls the tool with {@code args}, as `alang call` would: null for arguments its types do not take. With
     * {@code reached}, the statements it runs are added to it.
     */
    private static Made callTool(FnDecl f, Map<String, Object> args, Source src, long maxSteps, Host host, Set<Span> reached) {
        Object[] values = new Object[f.paramVars.size()];
        try {
            for (int i = 0; i < values.length; i++) {
                String name = f.paramVars.get(i).name;
                values[i] = !args.containsKey(name) && f.defaults.get(i) != null ? Values.copy(f.defaults.get(i).value, new Meter(0))
                    : JsonValues.fromJson(args.get(name), f.paramVars.get(i).type, name);
            }
        } catch (JsonValues.DecodeException e) {
            // A value the generator made that the type does not take: no call.
            return null;
        }
        Interpreter in = new Interpreter(src, new CappedOutput(0), maxSteps);
        in.host(host.approving((name, shown) -> true));
        Reach reach = reached == null ? null : new Reach(reached);
        if (reach != null) in.attach(reach);
        boolean novel = false;
        Object result;
        try {
            result = in.call(f, values, f.nameSpan);
        } catch (Trap t) {
            return new Made(in, t, null, reach != null && reach.novel);
        }
        novel = reach != null && reach.novel;
        if (f.ret instanceof Type.Void) return new Made(in, null, null, novel);
        try {
            JsonValues.toJson(result, f.ret);
            return new Made(in, null, null, novel);
        } catch (JsonValues.EncodeException e) {
            return new Made(in, null, new Unencodable(e.messageAt("result"), e.path().replaceAll("\\[[^\\]]*\\]", "[]")), novel);
        }
    }

    /** A `requires` of the entry point itself failed: the arguments were out of bounds, the caller's fault. */
    private static boolean ownPrecondition(Trap t, FnDecl f) {
        return t.code == Code.R0006 && t.span.equals(f.nameSpan);
    }

    private static String key(Trap t) {
        Span s = t.span;
        return t.code + " " + (s.file() == null ? "" : s.file().path) + ":" + s.line() + ":" + s.col();
    }

    // ------------------------------------------------------------------ values

    /** Values of type {@code t} within {@code schema}'s bounds, the plainest first, without repeats. */
    static List<Object> values(Type t, Map<String, Object> schema) {
        Set<Object> out = new LinkedHashSet<>();
        switch (t) {
            case Type.Prim p when p.kind() == PrimKind.BOOL -> {
                out.add(false);
                out.add(true);
            }
            case Type.Prim p when p.kind().isFloat -> {
                BigDecimal lo = decimal(schema, "minimum", "exclusiveMinimum");
                BigDecimal hi = decimal(schema, "maximum", "exclusiveMaximum");
                for (String v : new String[] {"0", "1", "-1", "0.5", "-2.25", "1000000000", "-1000000000", "1e-9"}) {
                    BigDecimal d = new BigDecimal(v);
                    if ((lo == null || d.compareTo(lo) > 0 || d.compareTo(lo) == 0 && schema.containsKey("minimum"))
                        && (hi == null || d.compareTo(hi) < 0 || d.compareTo(hi) == 0 && schema.containsKey("maximum"))) {
                        out.add(d);
                    }
                }
                if (lo != null && schema.containsKey("minimum")) out.add(lo);
                if (hi != null && schema.containsKey("maximum")) out.add(hi);
                if (out.isEmpty()) out.add(lo != null ? lo : BigDecimal.ZERO);
            }
            case Type.Prim p -> {
                BigInteger lo = integer(schema.get("minimum"), p.kind().min());
                BigInteger hi = integer(schema.get("maximum"), p.kind().max());
                BigInteger plain = lo.signum() > 0 ? lo : hi.signum() < 0 ? hi : BigInteger.ZERO;
                for (BigInteger v : new BigInteger[] {plain, BigInteger.ONE, BigInteger.TWO, BigInteger.ONE.negate(), lo, hi,
                    lo.add(BigInteger.ONE), hi.subtract(BigInteger.ONE), BigInteger.valueOf(100), BigInteger.valueOf(1000)}) {
                    if (v.compareTo(lo) >= 0 && v.compareTo(hi) <= 0) out.add(v);
                }
                // Contradictory bounds (`requires x > 5 and x < 3`, or `x > 255` for a u8) leave no value; every call then
                // breaks the contract, which the fuzzer leaves out, but each parameter still needs one value of its type.
                if (out.isEmpty()) out.add(lo.max(p.kind().min()).min(p.kind().max()));
            }
            case Type.Str s -> {
                int max = Math.min(s.cap(), intOf(schema.get("maxLength"), s.cap()));
                int min = intOf(schema.get("minLength"), 0);
                for (String text : texts(max, min)) out.add(text);
            }
            case Type.ListT _, Type.DequeT _ -> listValues(out, Type.elementOf(t), map(schema.get("items")), intOf(schema.get("minItems"), 0),
                Math.min(Type.capacity(t), intOf(schema.get("maxItems"), Type.capacity(t))));
            case Type.ArrayT a -> listValues(out, a.elem(), map(schema.get("items")), a.len(), a.len());
            case Type.StructT st -> {
                Map<String, Object> props = map(schema.get("properties"));
                Map<String, Object> plain = new LinkedHashMap<>();
                List<List<Object>> fields = new ArrayList<>();
                for (Field f : st.decl().fields) {
                    List<Object> vs = values(f.type, map(props.get(f.name)));
                    fields.add(vs);
                    plain.put(f.name, vs.get(0));
                }
                out.add(plain);
                for (int i = 0; i < fields.size(); i++) {
                    for (Object v : fields.get(i)) {
                        Map<String, Object> m = new LinkedHashMap<>(plain);
                        m.put(st.decl().fields.get(i).name, v);
                        out.add(m);
                    }
                }
            }
            case Type.SetT st -> {
                // Empty, then as many distinct values as fit, up to the capacity; then the largest numbers, and the
                // smallest.
                Map<String, Object> es = JsonValues.schema(st.elem());
                List<Object> vs = values(st.elem(), es);
                for (int n : new int[] {0, 1, Math.min(st.cap(), vs.size())}) out.add(new ArrayList<>(vs.subList(0, Math.min(n, vs.size()))));
                out.addAll(extremeRuns(st.elem(), es, Math.min(st.cap(), MAX_VALUES)));
            }
            case Type.MapT mt -> {
                List<Object> ks = values(mt.key(), JsonValues.schema(mt.key()));
                List<Object> vs = values(mt.value(), JsonValues.schema(mt.value()));
                int full = Math.min(mt.cap(), ks.size());
                for (int n : new int[] {0, 1, full}) out.add(entries(mt, ks, Math.min(n, ks.size()), i -> vs.get(i % vs.size())));
                // Full, every value the largest number, or the smallest: where a sum of the values overflows.
                for (Object e : extremes(mt.value(), JsonValues.schema(mt.value()))) out.add(entries(mt, ks, full, i -> e));
            }
            case Type.TupleT tt -> {
                // As a struct: the plainest of each element, then each element in turn through its values.
                List<Object> items = list(schema.get("prefixItems"));
                List<Object> plain = new ArrayList<>();
                List<List<Object>> elems = new ArrayList<>();
                for (int i = 0; i < tt.elems().size(); i++) {
                    Type et = tt.elems().get(i);
                    List<Object> vs = values(et, items != null && i < items.size() ? map(items.get(i)) : JsonValues.schema(et));
                    elems.add(vs);
                    plain.add(vs.get(0));
                }
                out.add(plain);
                for (int i = 0; i < elems.size(); i++) {
                    for (Object v : elems.get(i)) {
                        List<Object> m = new ArrayList<>(plain);
                        m.set(i, v);
                        out.add(m);
                    }
                }
            }
            case Type.EnumT et when JsonValues.nullable(et) != null -> {
                // An Option is null, or any value of its type: the plainest is a value, as a caller most often sends.
                Type inner = JsonValues.nullable(et);
                List<Object> vs = values(inner, JsonValues.schema(inner));
                out.add(vs.get(0));
                out.add(null);
                out.addAll(vs);
            }
            case Type.EnumT et -> {
                EnumDecl d = et.decl();
                for (Variant v : d.variants) {
                    if (v.payload.isEmpty()) {
                        out.add(v.name);
                    } else {
                        List<Object> payload = new ArrayList<>();
                        for (Type pt : v.payload) payload.add(values(pt, JsonValues.schema(pt)).get(0));
                        out.add(Map.of(v.name, payload));
                    }
                }
            }
            default -> out.add(null);
        }
        List<Object> list = new ArrayList<>(out);
        return list.size() > MAX_VALUES ? list.subList(0, MAX_VALUES) : list;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Object o) {
        return o instanceof List<?> l ? (List<Object>) l : null;
    }

    /** Lists (or arrays, when min == max) of min to max elements: the plainest, then full ones of many kinds. */
    private static void listValues(Set<Object> out, Type elem, Map<String, Object> items, int min, int max) {
        List<Object> vs = values(elem, items == null ? JsonValues.schema(elem) : items);
        out.add(repeat(vs.get(0), Math.max(min, 0)));
        if (min <= 1 && max >= 1) out.add(repeat(vs.get(0), 1));
        if (max > 0) {
            // As many as fit: each element the same, each different, each the last of the values tried, and each the
            // largest number or the smallest, whose sums and products overflow.
            out.add(repeat(vs.get(0), max));
            List<Object> distinct = new ArrayList<>();
            for (int i = 0; i < max; i++) distinct.add(distinct(elem, items, vs, i));
            out.add(distinct);
            out.add(repeat(vs.get(vs.size() - 1), max));
            if (vs.size() > 1) out.add(repeat(vs.get(1), max));
            for (Object e : extremes(elem, items == null ? JsonValues.schema(elem) : items)) out.add(repeat(e, max));
        }
    }

    /**
     * The largest and the smallest value of an integer type within its schema's bounds, to fill a collection with:
     * the values whose sums and products overflow. None for a type of another kind.
     */
    private static List<Object> extremes(Type t, Map<String, Object> schema) {
        if (!(t instanceof Type.Prim p) || !p.kind().isInt()) return List.of();
        BigInteger lo = integer(schema.get("minimum"), p.kind().min());
        BigInteger hi = integer(schema.get("maximum"), p.kind().max());
        return hi.equals(lo) ? List.of(hi) : List.of(hi, lo);
    }

    /**
     * For an integer type: up to {@code n} different values counting down from the largest within its schema's bounds,
     * and as many counting up from the smallest, each run in order. None for a type of another kind.
     */
    private static List<List<Object>> extremeRuns(Type t, Map<String, Object> schema, int n) {
        if (!(t instanceof Type.Prim p) || !p.kind().isInt()) return List.of();
        BigInteger lo = integer(schema.get("minimum"), p.kind().min());
        BigInteger hi = integer(schema.get("maximum"), p.kind().max());
        BigInteger count = BigInteger.valueOf(n).min(hi.subtract(lo).add(BigInteger.ONE));
        List<Object> top = new ArrayList<>();
        List<Object> bottom = new ArrayList<>();
        for (BigInteger i = BigInteger.ZERO; i.compareTo(count) < 0; i = i.add(BigInteger.ONE)) {
            top.add(hi.subtract(count).add(BigInteger.ONE).add(i));
            bottom.add(lo.add(i));
        }
        return List.of(top, bottom);
    }

    /** A map of type {@code mt}, as JSON, of the first {@code n} keys of {@code ks}, the i-th with {@code value(i)}. */
    private static Object entries(Type.MapT mt, List<Object> ks, int n, IntFunction<Object> value) {
        if (mt.key() instanceof Type.Str) {
            Map<String, Object> m = new LinkedHashMap<>();
            for (int i = 0; i < n; i++) m.put((String) ks.get(i), value.apply(i));
            return m;
        }
        List<Object> pairs = new ArrayList<>();
        for (int i = 0; i < n; i++) pairs.add(List.of(ks.get(i), value.apply(i)));
        return pairs;
    }

    /** The {@code i}-th of a run of different values of type {@code elem}, where the type has that many. */
    private static Object distinct(Type elem, Map<String, Object> items, List<Object> vs, int i) {
        if (elem instanceof Type.Prim p && p.kind().isInt()) {
            BigInteger lo = integer(items == null ? null : items.get("minimum"), p.kind().min());
            BigInteger hi = integer(items == null ? null : items.get("maximum"), p.kind().max());
            BigInteger v = (lo.signum() > 0 ? lo : BigInteger.ZERO).add(BigInteger.valueOf(i));
            return v.compareTo(hi) <= 0 ? v : vs.get(i % vs.size());
        }
        if (elem instanceof Type.Str s) {
            String w = word(i);
            return w.length() <= s.cap() ? w : vs.get(i % vs.size());
        }
        return vs.get(i % vs.size());
    }

    private static List<Object> repeat(Object v, int n) {
        List<Object> out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add(v);
        return out;
    }

    /**
     * Texts of {@code min} to {@code max} ASCII bytes, the empty one (or the shortest) first: one long word, words
     * that all differ separated by spaces, commas, semicolons, tabs or lines, "name number" and "key: value"
     * lines, rows of fields, numbers, and separators alone.
     */
    static List<String> texts(int max, int min) {
        Set<String> out = new LinkedHashSet<>();
        out.add("a".repeat(Math.min(min, max)));
        out.add(fill(max, i -> word(i), " "));
        out.add("a".repeat(max));
        out.add(fill(max, i -> word(i), ","));
        out.add(fill(max, i -> word(i), "\n"));
        out.add(fill(max, i -> word(i) + " " + (i + 1), "\n"));
        out.add(fill(max, i -> word(i) + ": " + (i + 1), "\n"));
        out.add(fill(max, i -> word(3 * i) + "," + word(3 * i + 1) + "," + word(3 * i + 2), "\n"));
        // Lines that differ from one another: 1 to 6 fields, a number last, a first field that grows.
        out.add(fill(max, i -> fields(i, i % 6 + 1, ","), "\n"));
        out.add(fill(max, i -> fields(i, i % 6 + 1, " "), "\n"));
        out.add(fill(max, i -> word(2 * i) + "," + word(2 * i + 1) + "," + (i + 1), "\n"));
        out.add(fill(max, i -> "a".repeat(8 * (i + 1)) + "," + (i + 1), "\n"));
        out.add(fill(max, i -> String.valueOf(i + 1), " "));
        out.add(fill(max, i -> String.valueOf(i + 1), ","));
        out.add(fill(max, i -> (i % 2 == 0 ? "-" : "") + (i + 1) + "." + (i % 10), " "));
        out.add(fill(max, i -> word(i), "\t"));
        out.add(fill(max, i -> word(i), ";"));
        out.add(",".repeat(max));
        out.add("\n".repeat(max));
        out.add(" ".repeat(max));
        out.add(fill(max, i -> word(i).toUpperCase(Locale.ROOT) + " " + word(i), " "));
        List<String> list = new ArrayList<>();
        for (String s : out) if (s.length() >= min && s.length() <= max) list.add(s);
        if (list.isEmpty()) list.add("a".repeat(min));
        return list;
    }

    /** {@code n} different words joined by {@code sep}, the {@code i}-th line of a text. */
    private static String fields(int i, int n, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < n; k++) sb.append(k == 0 ? "" : sep).append(word(6 * i + k));
        return sb.toString();
    }

    /** Pieces {@code piece(0)}, {@code piece(1)}, ... joined with {@code sep}, as many as fit in {@code max} bytes. */
    private static String fill(int max, IntFunction<String> piece, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; ; i++) {
            String p = (i == 0 ? "" : sep) + piece.apply(i);
            if (sb.length() + p.length() > max) break;
            sb.append(p);
        }
        return sb.toString();
    }

    /** a, b, ..., z, aa, ab, ...: the {@code i}-th word, all of them different. */
    static String word(int i) {
        StringBuilder sb = new StringBuilder();
        int n = i;
        do {
            sb.append((char) ('a' + n % 26));
            n = n / 26 - 1;
        } while (n >= 0);
        return sb.reverse().toString();
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> map(Object o) {
        return o instanceof Map<?, ?> ? (Map<String, Object>) o : Map.of();
    }

    static BigInteger integer(Object bound, BigInteger otherwise) {
        if (bound instanceof BigInteger b) return b;
        if (bound instanceof Number n) return new BigDecimal(n.toString()).toBigInteger();
        return otherwise;
    }

    private static BigDecimal decimal(Map<String, Object> schema, String inclusive, String exclusive) {
        Object b = schema.containsKey(inclusive) ? schema.get(inclusive) : schema.get(exclusive);
        return b == null ? null : new BigDecimal(b.toString());
    }

    static int intOf(Object bound, int otherwise) {
        return bound instanceof Number n ? (int) Math.max(0, Math.min(Integer.MAX_VALUE, n.longValue())) : otherwise;
    }
}
