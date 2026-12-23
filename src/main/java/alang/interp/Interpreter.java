package alang.interp;

import alang.ast.Ast.*;
import alang.ast.Builtin;
import alang.diag.*;
import alang.interp.Values.*;
import alang.types.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static alang.interp.Stdlib.items;
import static alang.interp.Stdlib.length;

/**
 * A tree-walking reference interpreter. It implements ALang semantics exactly: value
 * semantics for aggregates, checked arithmetic, bounds checks, contracts, loop limits.
 */
public final class Interpreter {
    public static final long DEFAULT_MAX_STEPS = 100_000_000L;

    private static final int NORMAL = 0;
    private static final int BREAK = 1;
    private static final int CONTINUE = 2;
    private static final int RETURN = 3;

    private final Source source;
    private final OutputStream out;
    /** The run's cost and budget: every statement, and all work on data, is charged to it. */
    final Meter meter;
    private Object retVal;

    /** The call stack, innermost first: the routine of each frame, its slots, and with a debugger where it is. */
    private final Deque<Frame> callStack = new ArrayDeque<>();

    /** Told of each statement and trap; null when no debugger is attached, as for every run but `alang debug`. */
    private Debugger debugger;
    /** Whether the debugger reads the variables in scope, which the frames then keep track of. */
    private boolean scoped;
    /** Answers the calls of host fns that the running test does not bind. */
    private Host host = Host.NONE;
    /** In a test: the function each host fn it binds runs instead. */
    private Map<FnDecl, FnDecl> bound = Map.of();
    /** Every call of a host fn the host answered, or failed to: {"fn", "args", and "result" or "error"}. */
    private final List<Object> hostCalls = new ArrayList<>();
    /** The trap the debugger was last told of, which every statement it unwinds through rethrows. */
    private Trap reported;
    /** For the checker: the calls already made from the code it evaluates, or null (see {@link KnownCalls}). */
    private KnownCalls knownCalls;

    /** print() formats into this fixed buffer, which goes to {@link #out} whenever it fills up. */
    final class PrintSink implements ByteSink {
        private final byte[] buf = new byte[8192];
        private int len;

        @Override
        public void write(int b) {
            if (len == buf.length) drain();
            buf[len++] = (byte) b;
        }

        @Override
        public void write(byte[] b, int off, int n) {
            while (n > 0) {
                if (len == buf.length) drain();
                int k = Math.min(n, buf.length - len);
                System.arraycopy(b, off, buf, len, k);
                len += k;
                off += k;
                n -= k;
            }
        }

        void drain() {
            if (recording != null) recording.write(buf, 0, len);
            try {
                out.write(buf, 0, len);
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            len = 0;
        }
    }

    final PrintSink printSink = new PrintSink();
    /** While a test written `prints "..."` runs: what it prints, which is compared with that text when it ends. */
    private ByteArrayOutputStream recording;

    /**
     * append() formats into the target's spare capacity. Bytes past the capacity are only counted, so
     * an append that does not fit is reported with its full length without its text being built.
     */
    static final class StrSink implements ByteSink {
        private final StrV dest;
        private int pos;
        long count;

        /** Writes after the text of {@code dest}, without changing its length, up to its capacity. */
        StrSink(StrV dest) {
            this.dest = dest;
            this.pos = dest.len;
        }

        @Override
        public void write(int b) {
            if (pos < dest.cap) dest.room(pos + 1)[pos++] = (byte) b;
            count++;
        }

        @Override
        public void write(byte[] b, int off, int n) {
            int k = Math.min(n, dest.cap - pos);
            if (k > 0) {
                System.arraycopy(b, off, dest.room(pos + k), pos, k);
                pos += k;
            }
            count += n;
        }
    }

    public Interpreter(Source source, OutputStream out, long maxSteps) {
        this(source, out, new Meter(maxSteps));
    }

    /** An interpreter whose run is charged to {@code meter}, which the host can also stop it with. */
    public Interpreter(Source source, OutputStream out, Meter meter) {
        this.source = source;
        this.out = out;
        this.meter = meter;
    }

    /** Sets the host that answers this run's calls of host fns. */
    public void host(Host h) {
        this.host = h;
    }

    /** Runs each host fn in {@code hosts} as the function it maps to, as a test that binds them does. */
    public void bind(Map<FnDecl, FnDecl> hosts) {
        this.bound = hosts;
    }

    /**
     * The calls of host fns the host was asked, in order, as JSON: {"fn": name, "args": {...}, "result": reply}, or
     * "error" with the failure in place of "result". {@link Host#replay} answers them again.
     */
    public List<Object> hostCalls() {
        return hostCalls;
    }

    /**
     * Attaches a debugger, which is told of each statement before it runs and of each trap before the stack
     * unwinds. It reads the run's frames and does not change them: the run computes the same values and steps.
     */
    public void attach(Debugger d) {
        this.debugger = d;
        this.scoped = d != null && d.readsScope();
    }

    /** Writes out what print() has formatted so far: a debugger calls it before it shows where the run stopped. */
    public void flushOutput() {
        printSink.drain();
        flush();
    }

    /**
     * Evaluates {@code e}, checked for a debugger, in a copy of {@code slots}: the frame of a stopped run, which it
     * cannot change. It has a budget of its own and writes what it prints to {@code out}.
     */
    public static Object evaluate(Source source, Expr e, Object[] slots, long maxSteps, OutputStream out) {
        Interpreter in = new Interpreter(source, out, maxSteps);
        in.callStack.push(new Frame("debugger", e.span, null, slots));
        try {
            return in.owned(e, slots);
        } finally {
            in.flushOutput();
        }
    }

    /**
     * For the checker: {@code e}, whose variables are all among {@code slots}, evaluated before the run as a run would
     * evaluate it, charging {@code meter}. What it prints is dropped; a call of a host fn traps R0015, as no host answers
     * here. A trap is what every run that reaches e meets: one met inside a function e calls comes as {@link InCall}.
     */
    public static Object evalKnown(Source source, Expr e, Object[] slots, Meter meter) {
        return evalKnown(source, e, slots, meter, null);
    }

    /** As {@link #evalKnown(Source, Expr, Object[], Meter)}, taking the calls {@code calls} has kept, and keeping its own. */
    public static Object evalKnown(Source source, Expr e, Object[] slots, Meter meter, KnownCalls calls) {
        Interpreter in = new Interpreter(source, OutputStream.nullOutputStream(), meter);
        in.knownCalls = calls;
        in.callStack.push(new Frame("check", e.span, null, slots));
        try {
            return in.owned(e, slots);
        } catch (Trap t) {
            throw in.located(t);
        }
    }

    /**
     * For the checker: runs the statement {@code s}, whose variables (but those it declares) are all among {@code slots},
     * as a run would, changing {@code slots}; as {@link #evalKnown}, what it prints is dropped, and the calls
     * {@code calls} has kept are taken (null for none). Whether it ran to its end, rather than leaving with a return,
     * break, continue or `?`.
     */
    public static boolean runKnown(Source source, Stmt s, Object[] slots, Meter meter, KnownCalls calls) {
        Interpreter in = new Interpreter(source, OutputStream.nullOutputStream(), meter);
        in.knownCalls = calls;
        in.callStack.push(new Frame("check", s.span, null, slots));
        try {
            return in.run(s, slots) == NORMAL;
        } catch (Escape e) {
            return false;
        } catch (Trap t) {
            throw in.located(t);
        }
    }

    /**
     * For the checker: whether the known value {@code v} matches the pattern {@code p}, as a match would decide; the
     * names it binds are set in a frame of {@code frameSize} slots of its own, which is then dropped.
     */
    public static boolean matchesKnown(Pattern p, Object v, int frameSize, Meter meter) {
        return new Interpreter(null, OutputStream.nullOutputStream(), meter).matches(p, v, new Object[frameSize]);
    }

    /** For the checker: how many elements, keys or bytes a `for` loop over the known value {@code coll} goes through. */
    public static int lengthKnown(Object coll) {
        return length(coll);
    }

    /**
     * A trap met inside a function that the code the checker evaluates calls: the trap, the call in that code which led
     * to it, and the function the trap is in, or null when it is at that call.
     */
    public static final class InCall extends RuntimeException {
        public final transient Trap trap;
        public final transient Span call;
        public final String function;

        InCall(Trap trap, Span call, String function) {
            super(trap.getMessage(), null, false, false);
            this.trap = trap;
            this.call = call;
            this.function = function;
        }
    }

    /**
     * The trap t as the checker reports it: as it is when met in the code evaluated, else an {@link InCall}, naming the
     * function where t is (null when that is the call itself, as for a `requires` it fails).
     */
    private RuntimeException located(Trap t) {
        if (callStack.size() < 2) return t;
        List<Frame> frames = new ArrayList<>(callStack);
        // Innermost first: the last is the checker's own, and the one before it the call made from there.
        Span call = frames.get(frames.size() - 2).site();
        if (t.span == null || t.span.equals(call)) return new InCall(t, call, null);
        // A failed `requires` is at the call, in the caller: the frame after the callee's.
        String where = t.code == Code.R0006 && frames.size() > 2 && t.span.equals(frames.get(0).site()) ? frames.get(1).name()
            : frames.get(0).name();
        return new InCall(t, call, where);
    }

    /** Evaluates a constant expression (the checker guarantees it needs no frame). */
    public static Object evalConst(Expr e) {
        Interpreter in = new Interpreter(null, OutputStream.nullOutputStream(), 0);
        return in.owned(e, null);
    }

    /**
     * The value of a constant computed by functions of the program (SPEC §3), within {@code maxSteps}; what it prints
     * goes to {@code out}. Reading another such constant that has no value yet throws {@link Pending}.
     */
    public static Object evalComputed(Expr e, long maxSteps, OutputStream out) {
        Interpreter in = new Interpreter(null, out, maxSteps);
        try {
            return in.owned(e, null);
        } finally {
            in.flush();
        }
    }

    /** A constant computed by functions was read before it had a value: the checker evaluates it first, then again. */
    public static final class Pending extends RuntimeException {
        public final ConstDecl constant;

        Pending(ConstDecl constant) {
            super(constant.name, null, false, false);
            this.constant = constant;
        }
    }

    private static Object constant(ConstDecl c) {
        if (c.value == null && c.computed) throw new Pending(c);
        return c.value;
    }

    /** What the run has cost so far, in steps (see {@link Meter}). */
    public long steps() {
        return meter.steps();
    }

    // =================================================================== entry points

    /** Calls a function with already-converted argument values. */
    public Object call(FnDecl f, Object[] args, Span site) {
        meter.at(site);
        try {
            return invoke(f, args, site);
        } catch (Trap t) {
            fillTrace(t);
            throw t;
        } finally {
            flush();
        }
    }

    /** The most bytes of JSON that a fn main(input: T) whose T is not a str reads from its standard input. */
    public static final int MAX_JSON_INPUT = 1 << 20;

    /** How many bytes of standard input fn main's parameter p takes: a str its capacity, any other type JSON. */
    public static int inputCapacity(LocalVar p) {
        return p.type instanceof Type.Str s ? s.cap() : MAX_JSON_INPUT;
    }

    /**
     * Runs fn main. A main that takes a str receives {@code input}, the program's standard input; input
     * longer than its capacity traps (R0004) before main starts.
     */
    public void runMain(FnDecl main, byte[] input) {
        Object[] args = new Object[main.paramVars.size()];
        if (args.length == 1 && !(main.paramVars.get(0).type instanceof Type.Str)) {
            // fn main(input: Config): the input is JSON for the type.
            LocalVar p = main.paramVars.get(0);
            Object v = input.length > MAX_JSON_INPUT ? null : JsonValues.decodeText(input, input.length, p.type);
            if (v == null) {
                Trap t = new Trap(input.length > MAX_JSON_INPUT ? Code.R0004 : Code.R0014, p.span, input.length > MAX_JSON_INPUT
                    ? "standard input exceeds " + MAX_JSON_INPUT + " bytes of JSON for `" + p.name + "`"
                    : "the standard input is not JSON of " + p.type + " for `" + p.name + "`");
                callStack.push(new Frame("fn main", main.nameSpan, main, new Object[main.locals.size()]));
                fillTrace(t);
                throw t;
            }
            args[0] = v;
        } else if (args.length == 1) {
            LocalVar p = main.paramVars.get(0);
            int cap = ((Type.Str) p.type).cap();
            if (input.length > cap) {
                Trap t = new Trap(Code.R0004, p.span, "standard input exceeds str capacity " + cap + " of `" + p.name + "`",
                    TrapHints.stdin(p.name, cap));
                callStack.push(new Frame("fn main", main.nameSpan, main, new Object[main.locals.size()]));
                fillTrace(t);
                throw t;
            }
            args[0] = StrV.of(input, input.length, cap);
        }
        call(main, args, main.nameSpan);
    }

    /**
     * Runs a test; a failure is a trap. A test written `traps R0006` passes only if its body stops with that
     * trap: a body that runs to its end, or stops with another trap, fails with R0005, as a failed assert does.
     */
    public void runTest(TestDecl t) {
        String entry = "test \"" + t.name + "\"";
        Trap got = null;
        if (t.expectedOutput != null) recording = new ByteArrayOutputStream();
        try {
            Object[] slots = new Object[t.locals.size()];
            callStack.push(new Frame(entry, t.span, t, slots));
            bound = t.hosts;
            spent.clear();
            long before = meter.spent();
            execBlock(t.body, slots);
            if (AUDIT) audit("test \"" + t.name + "\"", t.maxUnits, meter.spent() - before, t.span);
            callStack.pop();
        } catch (Trap trap) {
            fillTrace(trap);
            got = trap;
        } finally {
            bound = Map.of();
            flush();
        }
        byte[] printed = recording == null ? null : recording.toByteArray();
        recording = null;
        Code want = t.expectedTrap;
        // The output counts once the body has ended as the test expects: run to its end, or stopped with its trap.
        if (printed != null && (want == null ? got == null : got != null && got.code == want)
            && !Arrays.equals(printed, t.expectedOutput)) {
            Trap differs = new Trap(Code.R0005, t.outputSpan, outputDifference(t.expectedOutput, printed),
                "the text after `prints` is the whole output, byte for byte: each print ends its line with \\n, so "
                    + "`print(\"hi\")` prints \"hi\\n\"; a \"\"\" literal holds several lines");
            differs.trace.add(entry + " (entry point, line " + t.span.line() + ")");
            throw differs;
        }
        if (want == null) {
            if (got != null) throw got;
            return;
        }
        String expected = "expected trap " + want.name() + " (" + want.title + ")";
        if (got == null) {
            Trap missing = new Trap(Code.R0005, t.trapSpan, expected + ", but the test ran to its end without a trap");
            missing.trace.add(entry + " (entry point, line " + t.span.line() + ")");
            throw missing;
        }
        if (got.code != want) {
            java.io.ByteArrayOutputStream msg = new java.io.ByteArrayOutputStream();
            msg.writeBytes((expected + ", but got " + got.code.name() + " (" + got.code.title + "): ").getBytes(StandardCharsets.UTF_8));
            msg.writeBytes(got.messageBytes());
            Trap wrong = new Trap(Code.R0005, got.span, msg.toByteArray());
            wrong.trace.addAll(got.trace);
            throw wrong;
        }
    }

    /**
     * Why a test's output is not the text its `prints` gives: the first line that differs, both ways, with the bytes
     * that are not printable ASCII escaped as in a str literal.
     */
    static byte[] outputDifference(byte[] want, byte[] got) {
        List<byte[]> w = lines(want);
        List<byte[]> g = lines(got);
        int i = 0;
        while (i < w.size() && i < g.size() && Arrays.equals(w.get(i), g.get(i))) i++;
        ByteArrayOutputStream msg = new ByteArrayOutputStream();
        msg.writeBytes(utf8("the test printed " + got.length + " byte(s), not what `prints` expects: line " + (i + 1) + " is "));
        msg.writeBytes(utf8(i < g.size() ? quoted(g.get(i)) : "missing"));
        msg.writeBytes(utf8(", expected "));
        msg.writeBytes(utf8(i < w.size() ? quoted(w.get(i)) : "no line"));
        return msg.toByteArray();
    }

    /** The lines of {@code text}, each with its '\n'; the last without one when the text does not end with a newline. */
    private static List<byte[]> lines(byte[] text) {
        List<byte[]> out = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < text.length; i++) {
            if (text[i] == '\n') {
                out.add(Arrays.copyOfRange(text, start, i + 1));
                start = i + 1;
            }
        }
        if (start < text.length) out.add(Arrays.copyOfRange(text, start, text.length));
        return out;
    }

    /** A line as a str literal would write it: "total: 3\n". */
    private static String quoted(byte[] line) {
        StringBuilder sb = new StringBuilder("\"");
        for (byte b : line) {
            int c = b & 0xff;
            switch (c) {
                case '\n' -> sb.append("\\n");
                case '\t' -> sb.append("\\t");
                case '\r' -> sb.append("\\r");
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                default -> {
                    if (c >= 0x20 && c < 0x7f) sb.append((char) c);
                    else sb.append(String.format(java.util.Locale.ROOT, "\\x%02x", c));
                }
            }
        }
        return sb.append('"').toString();
    }

    private void fillTrace(Trap t) {
        if (!t.trace.isEmpty()) return;
        int i = 0;
        for (Frame c : callStack) {
            boolean outermost = ++i == callStack.size();
            // A call in an imported file names the file; the entry point is always in the main one.
            String where = outermost ? " (entry point, line " + c.site().line() + ")"
                : " (called at " + c.site().where(source) + ")";
            t.trace.add(c.name() + where);
        }
        callStack.clear();
    }

    private void flush() {
        try {
            out.flush();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** Counts a step, also without a budget (`--max-steps 0`), so that `run --json` reports the real count. */
    private void step(Span at) {
        meter.step(at);
    }

    String text(Span s) {
        Source file = s.file() != null ? s.file() : source;
        String t = file == null ? "" : file.text(s);
        return t.isEmpty() ? "?" : t;
    }

    // =================================================================== functions

    private Object invoke(FnDecl f, Object[] args, Span site) {
        Object[] slots = new Object[f.locals.size()];
        System.arraycopy(args, 0, slots, 0, f.params.size());
        return invokeIn(f, slots, site);
    }

    /**
     * Calls f with its arguments already in the first slots of {@code slots}, an array of f's own of the size of its
     * locals, which becomes the frame's: a call made here needs no second array.
     */
    Object invokeIn(FnDecl f, Object[] slots, Span site) {
        if (!AUDIT) return invokeBody(f, slots, site);
        long before = meter.spent();
        Object result = invokeBody(f, slots, site);
        audit("fn " + f.name, f.maxUnits, meter.spent() - before, f.span);
        return result;
    }

    /**
     * Whether every call of a function, a test and a builtin is checked against the step bound the checker found for it
     * ({@link Routine#maxUnits}, {@link Call#maxUnits}): the tests set it (system property {@code alang.auditSteps}), so
     * that a run that costs more than its bound says it can fails, with the routine or call that did.
     */
    static final boolean AUDIT = Boolean.getBoolean("alang.auditSteps");

    /** Fails when {@code spent} units of work went past {@code bound}, the bound of what {@code what} at {@code at} costs. */
    private void audit(String what, long bound, long spent, Span at) {
        if (bound >= 0 && spent > bound) {
            throw new AssertionError("step bound broken: " + what + " at " + at.where(source) + " cost " + spent
                + " units, more than its bound of " + bound);
        }
    }

    private Object invokeBody(FnDecl f, Object[] slots, Span site) {
        if (!f.captures.isEmpty()) {
            // A closure: its captures hold the copies made when it was last evaluated, which is for this call.
            Object[] copies = captures.get(f);
            int i = 0;
            for (LocalVar c : f.captures.keySet()) slots[c.slot] = copies[i++];
        }
        callStack.push(new Frame(f, site, slots));
        for (int k = 0, n = f.requires.size(); k < n; k++) {
            Expr r = f.requires.get(k);
            if (!evalBool(r, slots)) {
                throw new Trap(Code.R0006, site, "precondition of `" + f.name + "` failed: requires " + text(r.span),
                    TrapHints.precondition(f.name));
            }
        }
        retVal = null;
        if (f.host) {
            retVal = hostCall(f, slots, site);
        } else {
            try {
                execBlock(f.body, slots);
            } catch (Escape e) {
                // `e?` met an Option.None or a Result.Err: the function returns it.
                retVal = e.value;
            }
        }
        Object result = retVal == null ? null : Values.coerce(retVal, f.ret, meter);
        retVal = null;
        if (f.resultVar != null) slots[f.resultVar.slot] = result;
        for (int k = 0, n = f.ensures.size(); k < n; k++) {
            Expr e = f.ensures.get(k);
            if (!evalBool(e, slots)) {
                ByteArrayOutputStream msg = new ByteArrayOutputStream();
                msg.writeBytes(utf8("postcondition of `" + f.name + "` failed: ensures " + text(e.span)));
                if (f.resultVar != null) {
                    msg.writeBytes(utf8(" (result = "));
                    msg.writeBytes(Format.toBytes(result, f.ret));
                    msg.writeBytes(utf8(")"));
                }
                throw new Trap(Code.R0007, e.span, msg.toByteArray());
            }
        }
        callStack.pop();
        return result;
    }

    /** For each host fn with limits, what this run has asked of it so far: one count per limit, in its order. */
    private final Map<FnDecl, long[]> spent = new HashMap<>();

    /**
     * Counts a call of host fn f against its limits (SPEC §10.4), or traps R0017, counting nothing, when it would pass
     * one. A summed parameter counts as its absolute value, compared as an unsigned number, as the C backend does.
     */
    private void spend(FnDecl f, Object[] args, Span site) {
        long[] used = spent.computeIfAbsent(f, k -> new long[k.hostLimits.size()]);
        long[] next = used.clone();
        for (int i = 0; i < used.length; i++) {
            HostLimit l = f.hostLimits.get(i);
            long add = 1;
            if (l.param() >= 0) {
                long v = (Long) args[l.param()];
                add = Type.kind(f.paramVars.get(l.param()).type).signed && v < 0 ? -v : v;
            }
            if (Long.compareUnsigned(add, l.max() - used[i]) > 0) {
                throw new Trap(Code.R0017, site, "host fn `" + f.name + "` would pass its limit: " + text(l.span()));
            }
            next[i] = used[i] + add;
        }
        spent.put(f, next);
    }

    /**
     * A call of host fn f: the function a test binds it to runs, or else the host is asked, with the arguments as a
     * JSON object, and its reply is read as f's result. A call with no reply traps R0015, a reply not of f's type
     * R0016; both, and each reply, are recorded in {@link #hostCalls}.
     */
    private Object hostCall(FnDecl f, Object[] args, Span site) {
        if (!f.hostLimits.isEmpty()) spend(f, args, site);
        FnDecl impl = bound.get(f);
        if (impl != null) return invoke(impl, args, site);
        step(site);
        Map<String, Object> json = new LinkedHashMap<>();
        for (int i = 0; i < f.paramVars.size(); i++) {
            // Written as to_json writes it, as the C backend does: a NaN or a str that is not UTF-8 traps (R0013).
            LocalVar p = f.paramVars.get(i);
            ByteArrayOutputStream text = new Bytes();
            JsonText.write(text, args[i], p.type, site, meter);
            json.put(p.name, alang.util.Json.parse(text.toString(StandardCharsets.UTF_8)));
        }
        // The record shows no secret: it goes back to whoever made the call, as `call` and serve's results do.
        Map<String, Object> shown = new LinkedHashMap<>();
        for (LocalVar p : f.paramVars) shown.put(p.name, JsonValues.redacted(json.get(p.name), p.type));
        Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("fn", f.name);
        rec.put("args", shown);
        hostCalls.add(rec);
        // A failure of a call that holds a secret quotes nothing the host was sent or answered: either may be the secret.
        boolean secret = Type.holdsSecret(f.ret);
        for (LocalVar p : f.paramVars) secret |= Type.holdsSecret(p.type);
        if (f.confirm != null) {
            boolean ok;
            try {
                ok = host.approve(f.name, shown);
            } catch (Host.Failure e) {
                ok = false;
            }
            rec.put("approved", ok);
            if (!ok) throw new Trap(Code.R0018, site, "the call of host fn `" + f.name + "` was not approved");
        }
        Object reply;
        try {
            reply = host.call(f.name, json, shown, secret);
        } catch (Host.Failure e) {
            rec.put("error", e.getMessage());
            throw new Trap(Code.R0015, site, "host fn `" + f.name + "` failed: " + e.getMessage());
        }
        // Reading the reply costs what reading its text would, a secret's but the 24 bytes it is recorded as: the steps
        // a call reports must not tell how long a secret is.
        meter.bytes(alang.util.Json.write(JsonValues.redacted(reply, f.ret)).length());
        if (f.ret instanceof Type.Void) {
            rec.put("result", reply);
            return null;
        }
        Object value;
        try {
            value = JsonValues.fromJson(reply, f.ret, "reply");
        } catch (JsonValues.DecodeException e) {
            // A reply that does not fit a type with a secret in it is not shown: it may be the secret.
            rec.put("result", Type.holdsSecret(f.ret) ? JsonValues.REDACTED : reply);
            throw new Trap(Code.R0016, site, "host fn `" + f.name + "` replied with JSON that is not " + f.ret + ": "
                + e.getMessage());
        }
        rec.put("result", JsonValues.redacted(reply, f.ret));
        return value;
    }

    // =================================================================== statements

    private int execBlock(Block b, Object[] slots) {
        if (debugger != null) return debugBlock(b, slots);
        for (Stmt s : b.array()) {
            int r = exec(s, slots);
            if (r != NORMAL) return r;
        }
        return NORMAL;
    }

    /**
     * execBlock with a debugger attached: it is told of each statement first, and the variables declared in the
     * block go out of scope when it ends.
     */
    private int debugBlock(Block b, Object[] slots) {
        Frame frame = callStack.peek();
        int live = frame.liveCount();
        List<Stmt> stmts = b.stmts();
        int r = NORMAL;
        for (int k = 0; k < stmts.size(); k++) {
            Stmt s = stmts.get(k);
            // The run reaches a line anew unless the statement before it in this frame is on the same line, further
            // left: `a; b;` and `if c { a; }` reach their line once, and a loop on one line each time it goes round.
            Span prev = frame.last;
            boolean sameLine = prev != null && prev.line() == s.span.line() && prev.file() == s.span.file()
                && prev.col() < s.span.col();
            frame.at = s.span;
            frame.last = s.span;
            debugger.statement(s, !sameLine, frame, callStack.size());
            int mark = frame.liveCount();
            frame.mark = mark;
            try {
                r = exec(s, slots);
            } catch (Trap t) {
                if (t != reported) {
                    reported = t;
                    frame.at = s.span;
                    debugger.trap(t, frames());
                }
                throw t;
            }
            // A loop's variables, and the names an arm of a match binds, end with the statement.
            if (!(s instanceof Let || s instanceof Destructure)) frame.truncate(mark);
            if (r != NORMAL) break;
        }
        frame.truncate(live);
        return r;
    }

    /** The frames of the run, innermost first: for a debugger, which reads them where it stops. */
    public List<Frame> frames() {
        return List.copyOf(callStack);
    }

    /** With a debugger attached, notes that {@code v} now holds a value in the innermost frame. */
    private void bound(LocalVar v) {
        if (scoped && v != null) callStack.peek().bind(v);
    }

    /**
     * How a loop that gives a value ({@link LoopExpr}) left the let, assignment or return it is the value of, without a
     * value: a `return` in it, or a `break` or `continue` of a loop around that statement. It carries the code
     * {@link #exec} returns for the statement.
     */
    private static final class LoopEscape extends RuntimeException {
        final int code;

        LoopEscape(int code) {
            super(null, null, false, false);
            this.code = code;
        }
    }

    /** The loop that a `break v;` being carried out leaves, and v: what the {@link LoopExpr} of that loop evaluates to. */
    private Loop brokenWith;
    private Object breakValue;

    private int exec(Stmt s, Object[] slots) {
        try {
            return run(s, slots);
        } catch (LoopEscape e) {
            return e.code;
        }
    }

    /** A loop that gives a value: the value of the `break v;` that leaves it, or its else value. */
    private Object loopValue(LoopExpr l, Object[] slots) {
        int r = switch (l.loop) {
            case While w -> whileLoop(w, slots);
            case For f -> f.isRange() ? rangeLoop(f, slots) : eachLoop(f, slots);
        };
        if (brokenWith == l.loop) {
            Object v = breakValue;
            brokenWith = null;
            breakValue = null;
            return v;
        }
        if (r != NORMAL) throw new LoopEscape(r);
        return Values.coerce(owned(l.otherwise, slots), l.type, meter);
    }

    private int run(Stmt s, Object[] slots) {
        step(s.span);
        // The commonest statements first, in a method small enough for the JIT to inline: runOther is far past its limit.
        if (s instanceof Assign a) {
            assign(a, slots);
            return NORMAL;
        }
        if (s instanceof If i) return ifStmt(i, slots);
        if (s instanceof Let l) {
            slots[l.var.slot] = valueFor(l.init, l.var.type, slots);
            if (scoped) letBound(l);
            return NORMAL;
        }
        return runOther(s, slots);
    }

    /** With a debugger attached: names a match in the initializer of l bound are gone once l has its value. */
    private void letBound(Let l) {
        callStack.peek().truncate(callStack.peek().mark);
        bound(l.var);
    }

    private int ifStmt(If i, Object[] slots) {
        for (int k = 0, n = i.conds.size(); k < n; k++) if (evalBool(i.conds.get(k), slots)) return execBlock(i.blocks.get(k), slots);
        return i.elseBlock != null ? execBlock(i.elseBlock, slots) : NORMAL;
    }

    /** What e evaluates to, as a variable or place of type t stores it: a copy of its own, of the capacity of t. */
    private Object valueFor(Expr e, Type t, Object[] slots) {
        // A number or a bool is neither copied nor resized.
        return t instanceof Type.Prim ? eval(e, slots) : Values.coerce(owned(e, slots), t, meter);
    }

    private int runOther(Stmt s, Object[] slots) {
        return switch (s) {
            case Assign a -> throw new IllegalStateException("run handles an assignment");
            case If i -> throw new IllegalStateException("run handles an if");
            case Let l -> throw new IllegalStateException("run handles a let");
            case ExprStmt e -> {
                eval(e.expr, slots);
                yield NORMAL;
            }
            case Return r -> {
                retVal = r.value == null ? null : owned(r.value, slots);
                yield RETURN;
            }
            case For f -> f.isRange() ? rangeLoop(f, slots) : eachLoop(f, slots);
            case While w -> whileLoop(w, slots);
            case Break b -> {
                if (b.value != null) {
                    breakValue = Values.coerce(owned(b.value, slots), b.target.valueType, meter);
                    brokenWith = b.target;
                }
                jumpTarget = b.target;
                yield BREAK;
            }
            case Continue c -> {
                jumpTarget = c.target;
                yield CONTINUE;
            }
            case Match m -> match(m, slots);
            case Destructure d -> {
                // Matching the pattern binds its names; one that can fail has an else block, which leaves.
                Object v = Values.coerce(owned(d.init, slots), d.init.type, meter);
                if (scoped) callStack.peek().truncate(callStack.peek().mark);
                if (matches(d.pattern, v, slots) || d.elseBlock == null) yield NORMAL;
                int r = execBlock(d.elseBlock, slots);
                if (r == NORMAL) throw new IllegalStateException("the else block of a let ran to its end");
                yield r;
            }
            case Assert a -> {
                assertStmt(a, slots);
                yield NORMAL;
            }
        };
    }

    private void assign(Assign a, Object[] slots) {
        if (a.op != null) {
            assignOp(a, slots);
            return;
        }
        Object v = valueFor(a.value, a.target.type, slots);
        if (a.target instanceof Name n && !n.local.byRef) {
            slots[n.local.slot] = v;
            return;
        }
        assignPlace(a, v, slots);
    }

    /** `place = v` where the place is not a variable of the function's own. */
    private void assignPlace(Assign a, Object v, Object[] slots) {
        if (a.target instanceof Index ix) {
            if (ix.target.type instanceof Type.MapT mt) {
                // m[k] = v adds k when it is new: the one place where k need not be in the map yet.
                MapV m = (MapV) ref(ix.target, slots).get();
                Object key = Values.coerce(owned(ix.index, slots), mt.key(), meter);
                Stdlib.mapPut(m, key, v, mt.key(), ix.span, meter);
                return;
            }
            Object container = placeValue(ix.target, slots);
            long i = evalLong(ix.index, slots);
            // An array or list, the commonest: no Ref to make. An index out of bounds traps in elementRef.
            if (container instanceof ArrV arr && i >= 0 && i < arr.items.length) arr.items[(int) i] = v;
            else if (container instanceof ListV l && i >= 0 && i < l.len) l.items[(int) i] = v;
            else elementRef(container, i, ix).set(v);
            return;
        }
        ref(a.target, slots).set(v);
    }

    /** A compound assignment, `place op= value`. */
    private void assignOp(Assign a, Object[] slots) {
        int f = a.runtimePlan(PLANS[a.op.ordinal()]);
        // The right-hand side first, without a box where the plan works on longs or doubles.
        int c = f & CLASS;
        long n = 0;
        double d = 0;
        Object rhs = null;
        if (c == C_FLOAT) d = evalDouble(a.value, slots);
        else if (c != 0) n = evalLong(a.value, slots);
        else rhs = eval(a.value, slots);
        if (a.target instanceof Name name && !name.local.byRef) {
            // A variable of the function's own, the commonest target: no Ref to make.
            int slot = name.local.slot;
            Object old = slots[slot];
            slots[slot] = c == C_FLOAT ? (Object) fastFloat(f, (Double) old, d)
                : c != 0 ? (Object) compound(a, f, (Long) old, n) : compoundSlow(a, old, rhs);
            return;
        }
        Ref r = ref(a.target, slots);
        Object old = r.get();
        r.set(c == C_FLOAT ? (Object) fastFloat(f, (Double) old, d)
            : c != 0 ? (Object) compound(a, f, (Long) old, n) : compoundSlow(a, old, rhs));
    }

    /** {@code old op n} for a compound assignment whose plan f works on longs. */
    private long compound(Assign a, int f, long old, long n) {
        long v = fastLong(f, old, n);
        return v != UNSURE ? v : (Long) compoundSlow(a, old, n);
    }

    private Object compoundSlow(Assign a, Object old, Object rhs) {
        return arith(a.op, Type.kind(a.target.type), Type.kind(a.value.type), old, rhs, a.span, a.value);
    }

    /** What {@link #body} returns when the loop goes on with its next iteration. */
    private static final int GO = -1;

    /**
     * The loop that a `break label;` or `continue label;` being carried out jumps to; null for one without a
     * label, which jumps to the innermost loop.
     */
    private Loop jumpTarget;

    /** Runs the body of loop l once: GO when the loop goes on, else what the loop statement returns. */
    private int body(Loop l, Block b, Object[] slots) {
        int r = execBlock(b, slots);
        if (r == NORMAL) return GO;
        if (r == RETURN || jumpTarget != null && jumpTarget != l) return r;
        jumpTarget = null;
        return r == BREAK ? NORMAL : GO;
    }

    private int whileLoop(While w, Object[] slots) {
        Object lim = eval(w.limit, slots);
        PrimKind lk = Type.kind(w.limit.type);
        long count = 0;
        while (w.pattern == null ? evalBool(w.cond, slots)
            : matches(w.pattern, eval(w.cond, slots), slots) && (w.guard == null || evalBool(w.guard, slots))) {
            boolean exceeded = lk == PrimKind.U64 ? Long.compareUnsigned(count, (Long) lim) >= 0 : count >= (Long) lim;
            if (exceeded) {
                throw new Trap(Code.R0008, w.span, "while loop exceeded its limit of " + IntOps.toString(lk, (Long) lim)
                    + " iterations", TrapHints.loopLimit());
            }
            count++;
            step(w.span);
            int r = body(w, w.body, slots);
            if (r != GO) return r;
        }
        return NORMAL;
    }

    /**
     * `for i in a..b`, `a..=b`, either with `step k`, and with `rev` the same values last first. The differences
     * that decide when to stop are unsigned 64-bit, so nothing overflows near the ends of the type.
     */
    private int rangeLoop(For f, Object[] slots) {
        PrimKind k = Type.kind(f.var.type);
        long from = evalLong(f.from, slots);
        long to = evalLong(f.to, slots);
        long step = 1;
        if (f.step != null) {
            step = (Long) eval(f.step, slots);
            if (k.signed ? step <= 0 : step == 0) {
                throw new Trap(Code.R0013, f.step.span, "the step of a range must be positive, found " + IntOps.toString(k, step));
            }
        }
        int cmp = IntOps.compare(k, from, to);
        if (f.inclusive ? cmp > 0 : cmp >= 0) return NORMAL;
        long i = from;
        if (f.rev) {
            long span = to - from;
            i = from + (f.inclusive ? Long.divideUnsigned(span, step) : Long.divideUnsigned(span - 1, step)) * step;
        }
        while (true) {
            step(f.span);
            int r = iteration(f, slots, null, i);
            if (r != GO) return r;
            if (f.rev) {
                if (Long.compareUnsigned(i - from, step) < 0) break;
                i -= step;
            } else {
                int c = Long.compareUnsigned(to - i, step);
                if (f.inclusive ? c < 0 : c <= 0) break;
                i += step;
            }
        }
        return NORMAL;
    }

    /** One pass of a for loop's body with its variables set: {@code index} is for `for i, x in ...` only. */
    private int iteration(For f, Object[] slots, Object index, Object value) {
        if (f.indexVar != null) slots[f.indexVar.slot] = index;
        slots[f.var.slot] = value;
        bound(f.indexVar);
        bound(f.var);
        return body(f, f.body, slots);
    }

    private int eachLoop(For f, Object[] slots) {
        if (f.pieces() != null) return pieceLoop(f, f.pieces(), slots);
        if (f.inPlace) return inPlaceLoop(f, slots);
        // The collection is evaluated once and iterated as a snapshot: a copy, when it is a variable the body
        // may change, else the value itself.
        Object coll = f.snapshot ? owned(f.from, slots) : eval(f.from, slots);
        // A map gives its keys in order, or with `for k, v in m` each key with its value.
        MapV m = coll instanceof MapV mv ? mv : null;
        Object[] items = coll instanceof ArrV a ? a.items : coll instanceof ListV l ? l.items : null;
        int n = m != null ? m.len : length(coll);
        for (int k = 0; k < n; k++) {
            int i = f.rev ? n - 1 - k : k;
            step(f.span);
            int r = m != null ? iteration(f, slots, m.keys[i], f.indexVar != null ? m.vals[i] : m.keys[i])
                : iteration(f, slots, (long) i, items != null ? items[i] : coll instanceof DequeV d ? d.get(i)
                    : (Object) (long) (((StrV) coll).b[i] & 0xFF));
            if (r != GO) return r;
        }
        return NORMAL;
    }

    /**
     * `for x in mut xs`: x is a reference to each element where it is (to each value, for a map, with its key), so
     * that what the body does to x it does to the element. The body cannot use xs otherwise, so nothing moves.
     */
    private int inPlaceLoop(For f, Object[] slots) {
        Object coll = ref(f.from, slots).get();
        MapV m = coll instanceof MapV mv ? mv : null;
        int n = m != null ? m.len : length(coll);
        for (int k = 0; k < n; k++) {
            int i = f.rev ? n - 1 - k : k;
            step(f.span);
            Ref r = switch (coll) {
                case MapV mv -> new SlotRef(mv.vals, i);
                case ListV l -> new SlotRef(l.items, i);
                case ArrV a -> new SlotRef(a.items, i);
                case DequeV d -> new SlotRef(d.items, d.slot(i));
                default -> new ByteRef((StrV) coll, i);
            };
            int res = iteration(f, slots, m != null ? m.keys[i] : (Object) (long) i, r);
            if (res != GO) return res;
        }
        return NORMAL;
    }

    /**
     * `for x in split(s, sep)`, `for x in words(s)` and `for c in chars(s)`: the pieces of s, made one at a time
     * into a str of the capacity of s, which no piece can outgrow, or its code points. The loop variable is
     * read-only and anything that stores it copies it, so one buffer serves every piece.
     */
    private int pieceLoop(For f, Call c, Object[] slots) {
        if (c.builtin == Builtin.WINDOWS || c.builtin == Builtin.CHUNKS) return runLoop(f, c, slots);
        Expr src = c.args.get(0).expr();
        StrV s = (StrV) (f.snapshot ? owned(src, slots) : eval(src, slots));
        long index = 0;
        if (c.builtin == Builtin.CHARS) {
            for (int pos = 0; pos < s.len; ) {
                long d = Stdlib.utf8Next(s.b, s.len, pos);
                pos += (int) (d & 7);
                step(f.span);
                int r = iteration(f, slots, index++, d >>> 8);
                if (r != GO) return r;
            }
            return NORMAL;
        }
        byte[] sep = c.builtin == Builtin.SPLIT ? Stdlib.pattern(eval(c.args.get(1).expr(), slots), meter) : null;
        if (sep != null && sep.length == 0) throw new Trap(Code.R0013, c.span, "split separator is empty");
        meter.bytes(((Type.Str) src.type).cap());
        StrV piece = StrV.empty(((Type.Str) src.type).cap());
        int pos = 0;
        while (true) {
            int start;
            int end;
            if (sep != null) {
                int hit = Stdlib.find(s.b, s.len, sep, pos, meter);
                start = pos;
                end = hit < 0 ? s.len : hit;
                pos = hit < 0 ? -1 : hit + sep.length;
            } else {
                int from = pos;
                while (pos < s.len && Stdlib.isSpace(s.b[pos] & 0xFF)) pos++;
                if (pos == s.len) {
                    meter.bytes(pos - from);
                    break;
                }
                start = pos;
                while (pos < s.len && !Stdlib.isSpace(s.b[pos] & 0xFF)) pos++;
                end = pos;
                meter.bytes(pos - from);
            }
            step(f.span);
            int before = piece.len;
            meter.bytes(Math.max(before, end - start));
            piece.len = end - start;
            System.arraycopy(s.b, start, piece.room(piece.len), 0, piece.len);
            if (before > piece.len) Arrays.fill(piece.b, piece.len, before, (byte) 0);
            int r = iteration(f, slots, index++, piece);
            if (r != GO) return r;
            if (pos < 0) break;
        }
        return NORMAL;
    }

    /**
     * `for w in windows(xs, k)` and `for c in chunks(xs, k)`: each run of k elements in turn (each step one element on,
     * or k), copied into one list (str) of the capacity of xs, which the loop variable is.
     */
    private int runLoop(For f, Call c, Object[] slots) {
        Expr src = c.args.get(0).expr();
        Object xs = f.snapshot ? owned(src, slots) : eval(src, slots);
        long k = (Long) eval(c.args.get(1).expr(), slots);
        PrimKind kk = Type.kind(c.args.get(1).expr().type);
        if (IntOps.compare(kk, k, 1) < 0) {
            throw new Trap(Code.R0013, c.span, c.name + "() needs a size of at least 1, found " + IntOps.toString(kk, k));
        }
        int n = length(xs);
        // A size beyond any length: no window, and one chunk of everything.
        int size = Long.compareUnsigned(k, n) > 0 || (kk.signed && k < 0) ? n + 1 : (int) k;
        boolean windows = c.builtin == Builtin.WINDOWS;
        long index = 0;
        int cap = xs instanceof ArrV a ? a.items.length : Type.capacity(src.type);
        for (int pos = 0; windows ? pos + size <= n : pos < n; pos += windows ? 1 : size) {
            int len = Math.min(size, n - pos);
            step(f.span);
            meter.elements(len);
            Object piece;
            if (xs instanceof StrV str) {
                piece = new StrV(Arrays.copyOfRange(str.b, pos, pos + len), len, cap);
            } else {
                Object[] items = items(xs);
                Object[] out = new Object[cap];
                System.arraycopy(items, pos, out, 0, len);
                piece = new ListV(out, len);
            }
            int r = iteration(f, slots, index++, piece);
            if (r != GO) return r;
        }
        return NORMAL;
    }

    /** The element at index i of an array, list or str (a byte, as a number). */
    static Object element(Object coll, int i) {
        return switch (coll) {
            case ListV l -> l.items[i];
            case ArrV a -> a.items[i];
            case DequeV d -> d.get(i);
            default -> (long) (((StrV) coll).b[i] & 0xFF);
        };
    }

    private int match(Match m, Object[] slots) {
        Object v = eval(m.subject, slots);
        for (Arm arm : m.arms) {
            if (matches(arm.pattern(), v, slots) && (arm.guard() == null || evalBool(arm.guard(), slots))) {
                return execBlock(arm.body(), slots);
            }
        }
        throw new IllegalStateException("non-exhaustive match passed the checker");
    }

    /** Whether the value {@code v} matches the pattern; the names of a pattern that matches are bound in {@code slots}. */
    private boolean matches(Pattern p, Object v, Object[] slots) {
        return switch (p) {
            case WildPat w -> true;
            case BindPat b -> {
                // A copy, as the C backend makes: the arm may change the value it was taken from.
                slots[b.var.slot] = Values.copy(v, meter);
                bound(b.var);
                yield true;
            }
            case VariantPat vp -> {
                EnumV e = (EnumV) v;
                if (e.tag != vp.variant.index) yield false;
                if (vp.args != null) {
                    for (int i = 0; i < vp.args.size(); i++) if (!matches(vp.args.get(i), e.payload[i], slots)) yield false;
                }
                yield true;
            }
            case TuplePat tp -> {
                StructV t = (StructV) v;
                for (int i = 0; i < tp.elems.size(); i++) if (!matches(tp.elems.get(i), t.fields[i], slots)) yield false;
                yield true;
            }
            case ListPat lp -> {
                int n = length(v);
                if (lp.rest ? n < lp.named() : n != lp.named()) yield false;
                for (int i = 0; i < lp.prefix.size(); i++) if (!matches(lp.prefix.get(i), element(v, i), slots)) yield false;
                for (int i = 0; i < lp.suffix.size(); i++) {
                    if (!matches(lp.suffix.get(i), element(v, n - lp.suffix.size() + i), slots)) yield false;
                }
                yield true;
            }
            case StructPat sp -> {
                StructV t = (StructV) v;
                for (int i = 0; i < sp.fields.size(); i++) if (!matches(sp.fields.get(i), t.fields[sp.fieldIndexes[i]], slots)) yield false;
                yield true;
            }
            case OrPat o -> {
                for (Pattern alt : o.alts) if (matches(alt, v, slots)) yield true;
                yield false;
            }
            case RangePat r when v instanceof java.math.BigInteger x -> x.compareTo(r.lo) >= 0 && x.compareTo(r.hi) <= 0;
            case RangePat r -> {
                long x = (Long) v;
                // A u64 above 2^63 is a negative long: its order is the unsigned one.
                yield r.kind == PrimKind.U64
                    ? Long.compareUnsigned(x, r.lo.longValue()) >= 0 && Long.compareUnsigned(x, r.hi.longValue()) <= 0
                    : x >= r.lo.longValue() && x <= r.hi.longValue();
            }
            case IntPat ip -> v instanceof java.math.BigInteger x ? x.equals(ip.value) : ((Long) v) == ip.value.longValue();
            case StrPat sp -> {
                StrV s = (StrV) v;
                if (s.len != sp.value.length) yield false;
                meter.bytes(s.len);
                yield Arrays.equals(s.b, 0, s.len, sp.value, 0, sp.value.length);
            }
            case BoolPat bp -> (Boolean) v == bp.value;
        };
    }

    private void assertStmt(Assert a, Object[] slots) {
        Expr c = a.cond;
        if (c instanceof Binary b && (b.op.isEquality() || b.op.isOrdering())) {
            Object l = eval(b.left, slots);
            Object r = eval(b.right, slots);
            if (compare(b, l, r)) return;
            ByteArrayOutputStream msg = assertMessage(a);
            msg.writeBytes(utf8(" (left: "));
            msg.writeBytes(Format.toBytes(l, b.left.type));
            msg.writeBytes(utf8(", right: "));
            msg.writeBytes(Format.toBytes(r, b.right.type));
            msg.writeBytes(utf8(")"));
            throw new Trap(Code.R0005, a.span, msg.toByteArray());
        }
        if (!evalBool(c, slots)) throw new Trap(Code.R0005, a.span, assertMessage(a).toByteArray());
    }

    /** "assertion failed: ", the message's bytes if there is one, and the condition's source text. */
    private ByteArrayOutputStream assertMessage(Assert a) {
        ByteArrayOutputStream msg = new ByteArrayOutputStream();
        msg.writeBytes(utf8("assertion failed: "));
        if (a.message != null) {
            msg.writeBytes(a.message);
            msg.writeBytes(utf8(": "));
        }
        msg.writeBytes(utf8(text(a.cond.span)));
        return msg;
    }

    static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    // =================================================================== places

    /** A reference to storage: a variable slot, an element, a field or a string byte. */
    interface Ref {
        Object get();

        void set(Object v);
    }

    private record SlotRef(Object[] slots, int i) implements Ref {
        public Object get() {
            return slots[i];
        }

        public void set(Object v) {
            slots[i] = v;
        }
    }

    private record ByteRef(StrV s, int i) implements Ref {
        public Object get() {
            return (long) (s.b[i] & 0xFF);
        }

        public void set(Object v) {
            s.b[i] = (byte) (long) (Long) v;
        }
    }

    Ref ref(Expr place, Object[] slots) {
        return switch (place) {
            case Name n -> {
                if (n.local.byRef) yield (Ref) slots[n.local.slot];
                yield new SlotRef(slots, n.local.slot);
            }
            case FieldAccess f -> new SlotRef(((StructV) placeValue(f.target, slots)).fields, f.fieldIndex);
            case Index ix -> {
                Object container = placeValue(ix.target, slots);
                if (ix.target.type instanceof Type.MapT mt) {
                    // m[k] as a place is the value k has, so k must be there (R0003), as when it is read; it is looked up
                    // now, where the place is evaluated. Only `m[k] = v` adds a key (see assign). Nothing can add or remove
                    // a key while the place is in use: a `mut` argument's map is in no other argument (E0208).
                    MapV m = (MapV) container;
                    yield new SlotRef(m.vals, Stdlib.mapIndex(m, eval(ix.index, slots), mt.key(), ix.span, meter));
                }
                long i = evalLong(ix.index, slots);
                yield elementRef(container, i, ix);
            }
            default -> throw new IllegalStateException("not a place");
        };
    }

    /**
     * What the place {@code place} holds: {@code ref(place, slots).get()}, with the same checks, in the same order, at
     * the same cost, but without making a Ref for it or for each place it is part of.
     */
    private Object placeValue(Expr place, Object[] slots) {
        return switch (place) {
            case Name n -> local(n.local, slots);
            case FieldAccess f -> ((StructV) placeValue(f.target, slots)).fields[f.fieldIndex];
            case Index ix -> {
                Object container = placeValue(ix.target, slots);
                if (ix.target.type instanceof Type.MapT mt) {
                    MapV m = (MapV) container;
                    yield m.vals[Stdlib.mapIndex(m, eval(ix.index, slots), mt.key(), ix.span, meter)];
                }
                yield element(container, evalLong(ix.index, slots), ix);
            }
            default -> throw new IllegalStateException("not a place");
        };
    }

    /**
     * Element i of an array, list, deque or str: {@code elementRef(container, i, ix).get()}, without the Ref. An index
     * out of bounds traps there, as does every index of a u64 past the largest long, which is negative here.
     */
    private Object element(Object container, long i, Index ix) {
        if (container instanceof ArrV a) {
            Object[] items = a.items;
            if (i >= 0 && i < items.length) return items[(int) i];
        } else if (container instanceof ListV l) {
            if (i >= 0 && i < l.len) return l.items[(int) i];
        }
        return elementRef(container, i, ix).get();
    }

    private Ref elementRef(Object container, long i, Index ix) {
        PrimKind ik = Type.kind(ix.index.type);
        int len = length(container);
        if ((ik == PrimKind.U64 ? Long.compareUnsigned(i, len) >= 0 : (i < 0 || i >= len))) {
            throw new Trap(Code.R0003, ix.span, "index " + IntOps.toString(ik, i) + " is out of bounds for length " + len,
                TrapHints.index(text(ix.index.span), text(ix.target.span)));
        }
        return switch (container) {
            case ArrV a -> new SlotRef(a.items, (int) i);
            case ListV l -> new SlotRef(l.items, (int) i);
            case DequeV d -> new SlotRef(d.items, d.slot((int) i));
            default -> new ByteRef((StrV) container, (int) i);
        };
    }

    // =================================================================== expressions


    /** Evaluates an expression to a value that the caller may store (aggregates are copied). */
    Object owned(Expr e, Object[] slots) {
        Object v = eval(e, slots);
        return Type.isAggregate(e.type) && stored(e) ? Values.copy(v, meter) : v;
    }

    /**
     * Whether {@code e} evaluates to storage that something else keeps, so that a value taken from it must be copied:
     * a place, or a constant of a file imported under a name (`ns.C`), which is no place, as nothing can assign to it.
     */
    static boolean stored(Expr e) {
        return e.isPlace() || e instanceof FieldAccess f && f.constant != null;
    }

    Object eval(Expr e, Object[] slots) {
        // The commonest expressions first, in a method small enough to inline: the switch of evalNode tries its cases
        // one after another.
        if (e instanceof Name n && n.function == null && n.capacity == null && n.local != null) {
            Object v = slots[n.local.slot];
            return n.local.byRef ? ((Ref) v).get() : v;
        }
        if (e instanceof Binary b) return binary(b, slots);
        if (e instanceof IntLit i) return i.runtimeValue();
        return evalNode(e, slots);
    }

    /**
     * {@link #eval} of an expression whose type is an integer of 64 bits or fewer, without a box for what it comes to or
     * for what the operations in it come to: the same value, traps and steps.
     */
    private long evalLong(Expr e, Object[] slots) {
        if (e instanceof Binary b) {
            int f = b.runtimePlan(PLANS[b.op.ordinal()]);
            return (f & CLASS) != 0 ? binaryLong(b, f, slots) : (Long) binarySlow(b, slots);
        }
        if (e instanceof Index ix && !(ix.target.type instanceof Type.MapT)) {
            Object container = eval(ix.target, slots);
            long i = evalLong(ix.index, slots);
            // A byte of a str, without a box.
            if (container instanceof StrV s && i >= 0 && i < s.len) return s.b[(int) i] & 0xFF;
            return (Long) element(container, i, ix);
        }
        if (e instanceof Convert c) return convertLong(c, slots);
        return (Long) eval(e, slots);
    }

    /** A conversion to an integer of 64 bits or fewer: from another such, the commonest, without a box. */
    private long convertLong(Convert c, Object[] slots) {
        PrimKind from = Type.kind(c.arg.type);
        if (from == null || from == PrimKind.BOOL || from.isFloat || from.wide()) return (Long) convert(c, eval(c.arg, slots));
        long n = evalLong(c.arg, slots);
        return from == c.target ? n : IntOps.convertInt(from, c.target, n, c.span);
    }

    /** {@link #eval} of a bool, as {@link #evalLong} of an integer. */
    private boolean evalBool(Expr e, Object[] slots) {
        if (e instanceof Binary b) return binaryBool(b, b.runtimePlan(PLANS[b.op.ordinal()]), slots);
        if (e instanceof Unary u) return !evalBool(u.operand, slots);
        return (Boolean) eval(e, slots);
    }

    /** {@link #eval} of a float, as {@link #evalLong} of an integer. */
    private double evalDouble(Expr e, Object[] slots) {
        if (e instanceof Binary b) return binaryDouble(b, b.runtimePlan(PLANS[b.op.ordinal()]), slots);
        return (Double) eval(e, slots);
    }

    private Object evalNode(Expr e, Object[] slots) {
        // As in run: the commonest nodes in a method small enough to inline, the rest in one that is not.
        if (e instanceof Index ix) return index(ix, slots);
        if (e instanceof FieldAccess f) return field(f, slots);
        if (e instanceof Call c) {
            if (c.asExpr != null) return eval(c.asExpr, slots);
            if (c.builtin != null) return builtin(c, slots);
            return c.fn != null ? callUser(c, slots) : callValue((FnDecl) local(c.fnParam, slots), c.args, c.span, slots);
        }
        return evalOther(e, slots);
    }

    private Object index(Index ix, Object[] slots) {
        Object container = eval(ix.target, slots);
        if (ix.target.type instanceof Type.MapT mt) {
            return Stdlib.mapGet((MapV) container, eval(ix.index, slots), mt.key(), ix.span, meter);
        }
        return element(container, evalLong(ix.index, slots), ix);
    }

    private static Object noPayload(FieldAccess f) {
        return new EnumV(f.variant.index, new Object[0]);
    }

    private Object field(FieldAccess f, Object[] slots) {
        if (f.constant != null) return constant(f.constant);
        if (f.function != null) return f.function;
        return f.variant != null ? noPayload(f) : ((StructV) eval(f.target, slots)).fields[f.fieldIndex];
    }

    private Object evalOther(Expr e, Object[] slots) {
        return switch (e) {
            case Index ix -> index(ix, slots);
            case FieldAccess f -> field(f, slots);
            case Call c -> throw new IllegalStateException("evalNode handles a call");
            case IntLit i -> i.runtimeValue();
            case FloatLit f -> f.valueAs(Type.kind(f.type));
            case StrLit s -> {
                meter.bytes(s.value.length);
                yield new StrV(s.value.clone(), s.value.length);
            }
            case BoolLit b -> b.value;
            case Name n -> {
                if (n.function != null) yield n.function;
                if (n.capacity != null) yield n.capacity;
                if (n.local == null) yield constant(n.constant);
                Object v = slots[n.local.slot];
                yield n.local.byRef ? ((Ref) v).get() : v;
            }
            case CallValue c -> callValue((FnDecl) eval(c.callee, slots), c.args, c.span, slots);
            case Lambda l -> {
                capture(l, slots);
                yield l.fn;
            }
            case VariantCall v -> {
                if (v.asCall != null) yield v.asCall.asExpr != null ? eval(v.asCall.asExpr, slots) : callUser(v.asCall, slots);
                if (v.asValueCall != null) yield eval(v.asValueCall, slots);
                Object[] payload = new Object[v.args.size()];
                for (int i = 0; i < payload.length; i++) {
                    payload[i] = Values.coerce(owned(v.args.get(i).expr(), slots), v.variant.payload.get(i), meter);
                }
                yield new EnumV(v.variant.index, payload);
            }
            case StructLit s -> {
                Object[] given = new Object[s.fields.size()];
                for (int i = 0; i < given.length; i++) given[i] = owned(s.fields.get(i).value(), slots);
                Object[] fields = new Object[s.decl.fields.size()];
                for (int i = 0; i < fields.length; i++) fields[i] = Values.coerce(given[s.order[i]], s.decl.fields.get(i).type, meter);
                yield new StructV(fields);
            }
            case Convert c -> convert(c, eval(c.arg, slots));
            case Resize r -> resize(r, eval(r.arg, slots));
            case Unary u -> {
                if (u.op == UnOp.NOT) yield !evalBool(u.operand, slots);
                Object v = eval(u.operand, slots);
                yield switch (u.op) {
                    case NOT -> throw new IllegalStateException("not is worked out above");
                    // Explicit boxing: a plain ?: would promote the long branch to double.
                    case NEG -> Type.isFloat(u.type) ? (Object) round(-(Double) v, u.type)
                        : v instanceof java.math.BigInteger x ? (Object) IntOps.negWide(Type.kind(u.type), x, u.span)
                        : (Object) IntOps.neg(Type.kind(u.type), (Long) v, u.span);
                    case BNOT -> v instanceof java.math.BigInteger x ? (Object) IntOps.bnotWide(Type.kind(u.type), x)
                        : (Object) IntOps.bnot(Type.kind(u.type), (Long) v);
                };
            }
            case Binary b -> binary(b, slots);
            case Try t -> tryValue(t, slots);
            case ArrayLit a when a.type instanceof Type.MapT mt -> {
                meter.slots(2L * mt.cap());
                MapV m = new MapV(new Object[mt.cap()], new Object[mt.cap()], 0);
                for (Expr x : a.elems) {
                    StructV pair = (StructV) owned(x, slots);
                    Stdlib.mapPut(m, Values.coerce(pair.fields[0], mt.key(), meter), Values.coerce(pair.fields[1], mt.value(), meter),
                        mt.key(), a.span, meter);
                }
                yield m;
            }
            case ArrayLit a when a.type instanceof Type.SetT st -> {
                meter.slots(st.cap());
                ListV s = new ListV(new Object[st.cap()], 0);
                for (Expr x : a.elems) Stdlib.setInsert(s, Values.coerce(owned(x, slots), st.elem(), meter), st.elem(), a.span, meter);
                yield s;
            }
            case ArrayLit a when a.type instanceof Type.DequeT dq -> {
                Object[] vals = new Object[dq.cap()];
                for (int i = 0; i < a.elems.size(); i++) vals[i] = Values.coerce(owned(a.elems.get(i), slots), dq.elem(), meter);
                meter.slots(dq.cap());
                yield new DequeV(vals, 0, a.elems.size());
            }
            case ArrayLit a -> {
                Type elem = Type.elementOf(a.type);
                Object[] vals = new Object[a.elems.size()];
                for (int i = 0; i < vals.length; i++) vals[i] = Values.coerce(owned(a.elems.get(i), slots), elem, meter);
                meter.slots(a.type instanceof Type.ListT l ? l.cap() : vals.length);
                yield a.type instanceof Type.ListT l ? new ListV(Arrays.copyOf(vals, l.cap()), vals.length) : new ArrV(vals);
            }
            case IfExpr i -> Values.coerce(owned(evalBool(i.cond, slots) ? i.then : i.otherwise, slots), i.type, meter);
            case MatchExpr m -> {
                Object v = eval(m.subject, slots);
                for (ExprArm arm : m.arms) {
                    if (matches(arm.pattern(), v, slots) && (arm.guard() == null || evalBool(arm.guard(), slots))) {
                        yield Values.coerce(owned(arm.value(), slots), m.type, meter);
                    }
                }
                throw new IllegalStateException("non-exhaustive match passed the checker");
            }
            case SliceExpr s -> {
                Object xs = eval(s.target, slots);
                long from = s.from == null ? 0L : (Long) eval(s.from, slots);
                long to = s.to == null ? (long) length(xs) : (Long) eval(s.to, slots);
                PrimKind fk = s.from == null ? PrimKind.I64 : Type.kind(s.from.type);
                PrimKind tk = s.to == null ? PrimKind.I64 : Type.kind(s.to.type);
                yield Stdlib.slice(xs, s.type, from, fk, to, tk, s.span, meter);
            }
            case LoopExpr l -> loopValue(l, slots);
            case TupleLit t -> {
                List<Type> elems = ((Type.TupleT) t.type).elems();
                Object[] vals = new Object[t.elems.size()];
                for (int i = 0; i < vals.length; i++) vals[i] = Values.coerce(owned(t.elems.get(i), slots), elems.get(i), meter);
                yield new StructV(vals);
            }
            case Repeat r -> {
                Type elem = Type.elementOf(r.type);
                Object v = Values.coerce(owned(r.value, slots), elem, meter);
                int cap = r.type instanceof Type.ListT l ? l.cap() : r.n;
                Object[] items = new Object[cap];
                meter.slots(cap);
                for (int i = 0; i < r.n; i++) items[i] = i == 0 ? v : Values.copy(v, meter);
                yield r.type instanceof Type.ListT ? new ListV(items, r.n) : new ArrV(items);
            }
        };
    }

    static double round(double d, Type t) {
        return Type.kind(t) == PrimKind.F32 ? (double) (float) d : d;
    }

    private Object callUser(Call c, Object[] slots) {
        FnDecl f = c.fn;
        Object[] args = new Object[f.locals.size()];
        for (int i = 0, n = f.params.size(); i < n; i++) {
            LocalVar p = f.paramVars.get(i);
            Expr a = c.args.get(i).expr();
            // A function given by name is not a value: the instance calls the function it was made for. A closure
            // given so copies the variables it reads, now.
            if (p.type instanceof Type.FnT && i < f.fnArgs.size() && f.fnArgs.get(i) != null) {
                if (a instanceof Lambda l) capture(l, slots);
                continue;
            }
            args[i] = p.byRef ? ref(a, slots) : Values.coerce(eval(a, slots), p.type, meter);
        }
        // What the caller does with the result is charged at the caller's statement, not the callee's last.
        Span caller = meter.at();
        // The checker's own calls, from the code it evaluates, may have been made before.
        Object result = knownCalls != null && callStack.size() == 1 ? knownCalls.call(this, f, args, c.span) : invokeIn(f, args, c.span);
        meter.at(caller);
        return result;
    }

    /** The value of a local variable: what its slot holds, or for one that names storage elsewhere, what that holds. */
    private static Object local(LocalVar v, Object[] slots) {
        Object o = slots[v.slot];
        return v.byRef ? ((Ref) o).get() : o;
    }

    /** For each closure that reads variables around it: the copies of them its last evaluation made. */
    private final Map<FnDecl, Object[]> captures = new HashMap<>();

    /**
     * Evaluates the closure {@code l}: copies the variables it reads, which its calls see. A closure is called only while
     * the call it was passed to runs (the checker keeps it from being stored), so no call of it sees another's copies.
     */
    private void capture(Lambda l, Object[] slots) {
        FnDecl f = l.fn;
        if (f.captures.isEmpty()) return;
        Object[] copies = new Object[f.captures.size()];
        int i = 0;
        for (LocalVar outer : f.captures.values()) copies[i++] = Values.copy(local(outer, slots), meter);
        captures.put(f, copies);
    }

    /** A call of a function value, the function {@code f}, with the values of {@code args}. */
    private Object callValue(FnDecl f, List<Arg> args, Span at, Object[] slots) {
        Object[] vals = new Object[f.locals.size()];
        for (int i = 0, n = f.params.size(); i < n; i++) vals[i] = Values.coerce(eval(args.get(i).expr(), slots), f.paramVars.get(i).type, meter);
        Span caller = meter.at();
        Object result = invokeIn(f, vals, at);
        meter.at(caller);
        return result;
    }

    private Object binary(Binary b, Object[] slots) {
        int f = b.runtimePlan(PLANS[b.op.ordinal()]);
        if (f == OP_SLOW) return binarySlow(b, slots);
        if ((f & CLASS) == 0 || (f & 15) >= EQ) return binaryBool(b, f, slots);
        // Not a ?: expression, which would turn the long of an integer into a double.
        if ((f & CLASS) == C_FLOAT) return binaryDouble(b, f, slots);
        return binaryLong(b, f, slots);
    }

    /** A binary operation by arith or compare, whatever its operands. */
    private Object binarySlow(Binary b, Object[] slots) {
        Object l = eval(b.left, slots);
        Object r = eval(b.right, slots);
        if (b.op.isEquality() || b.op.isOrdering()) return compare(b, l, r);
        return arith(b.op, Type.kind(b.left.type), Type.kind(b.right.type), l, r, b.span, b.right);
    }

    /** A binary operation that gives an integer, whose plan f works on longs. */
    private long binaryLong(Binary b, int f, Object[] slots) {
        long x = evalLong(b.left, slots);
        long y = evalLong(b.right, slots);
        long v = fastLong(f, x, y);
        return v != UNSURE ? v
            : (Long) arith(b.op, Type.kind(b.left.type), Type.kind(b.right.type), x, y, b.span, b.right);
    }

    /** A binary operation of plan f that gives a bool: `and`, `or` or a comparison. */
    private boolean binaryBool(Binary b, int f, Object[] slots) {
        if (f == OP_AND) return evalBool(b.left, slots) && evalBool(b.right, slots);
        if (f == OP_OR) return evalBool(b.left, slots) || evalBool(b.right, slots);
        if (f == OP_SLOW) return (Boolean) binarySlow(b, slots);
        if ((f & CLASS) == C_FLOAT) {
            double x = evalDouble(b.left, slots);
            return order(f & 15, x, evalDouble(b.right, slots));
        }
        // Unsigned longs are in the order of signed ones with the top bit of each flipped.
        long flip = (f & CLASS) == C_U64 ? Long.MIN_VALUE : 0;
        long x = evalLong(b.left, slots);
        return order(f & 15, x ^ flip, evalLong(b.right, slots) ^ flip);
    }

    /** A binary operation of plan f that gives a float. */
    private double binaryDouble(Binary b, int f, Object[] slots) {
        double x = evalDouble(b.left, slots);
        return fastFloat(f, x, evalDouble(b.right, slots));
    }

    /*
     * The fast path of the commonest operators. A binary operation and a compound assignment keep, as their node's
     * runtimePlan, how their operator runs: worked out on its first run from the operator and the kinds of its
     * operands, as (kind << 8) | (class << 4) | operator. For two integers of the same kind (of 64 bits or fewer) or two floats of the same kind, fastLong(), fastFloat() or order() works out the result in a few
     * instructions, on longs and doubles rather than their boxes; fastLong() returns UNSURE whenever it cannot be sure
     * of it (an overflow, a division by zero, ...), and arith then runs the operation, trapping as it does. A shift of an integer of 64 bits or fewer has a plan of its own
     * (C_SHL, C_SHR), whatever the kind of its amount. Any other operator on an i128 or u128, a bool and anything
     * else run there too. The results, and the steps a run counts, are the same either way.
     */
    /** The bits of a plan that hold its class: 0 for a plan of OP_SLOW, OP_AND or OP_OR. */
    private static final int CLASS = 0xF0;
    private static final int OP_SLOW = 1;
    private static final int OP_AND = 2;
    private static final int OP_OR = 3;
    private static final int C_I64 = 1 << 4;
    private static final int C_NARROW = 2 << 4;
    private static final int C_FLOAT = 3 << 4;
    private static final int C_SHL = 4 << 4;
    private static final int C_SHR = 5 << 4;
    private static final int C_U64 = 6 << 4;
    private static final int ADD = 1, SUB = 2, MUL = 3, DIV = 4, MOD = 5, BAND = 6, BOR = 7, BXOR = 8, EQ = 9,
        NE = 10, LT = 11, LE = 12, GT = 13, GE = 14;
    private static final PrimKind[] KINDS = PrimKind.values();
    /** For each kind, by its ordinal: its smallest and largest value, its width, as fastNarrow and the shifts use them. */
    private static final long[] MIN = new long[KINDS.length];
    private static final long[] MAX = new long[KINDS.length];
    private static final int[] BITS = new int[KINDS.length];

    static {
        for (PrimKind k : KINDS) {
            if (k == PrimKind.BOOL || k.isFloat || k.wide()) continue;
            MIN[k.ordinal()] = IntOps.minValue(k);
            MAX[k.ordinal()] = IntOps.maxValue(k);
            BITS[k.ordinal()] = k.bits;
        }
    }

    /** For each operator, what works out its plan from the types of its operands: one function each, made once. */
    private static final java.util.function.ToIntBiFunction<Type, Type>[] PLANS = plans();

    @SuppressWarnings("unchecked")
    private static java.util.function.ToIntBiFunction<Type, Type>[] plans() {
        BinOp[] ops = BinOp.values();
        java.util.function.ToIntBiFunction<Type, Type>[] out = new java.util.function.ToIntBiFunction[ops.length];
        for (BinOp op : ops) out[op.ordinal()] = (l, r) -> classify(op, Type.kind(l), Type.kind(r));
        return out;
    }

    /** The plan of op on a left operand of kind k and a right one of kind rk (either null when not a number). */
    static int classify(BinOp op, PrimKind k, PrimKind rk) {
        if (op == BinOp.AND) return OP_AND;
        if (op == BinOp.OR) return OP_OR;
        if ((op == BinOp.SHL || op == BinOp.SHR) && k != null && rk != null && !k.isFloat && !k.wide() && k != PrimKind.BOOL
            && !rk.isFloat && !rk.wide() && rk != PrimKind.BOOL) {
            // An integer of 64 bits or fewer shifted by one: the amount's own kind matters only for the trap of one
            // out of range, which arith makes.
            return k.ordinal() << 8 | (op == BinOp.SHL ? C_SHL : C_SHR);
        }
        if (k == null || k != rk || k == PrimKind.BOOL || k.wide()) return OP_SLOW;
        int o = switch (op) {
            case ADD -> ADD;
            case SUB -> SUB;
            case MUL -> MUL;
            case DIV -> DIV;
            case MOD -> k.isFloat ? 0 : MOD;
            case BAND -> k.isFloat ? 0 : BAND;
            case BOR -> k.isFloat ? 0 : BOR;
            case BXOR -> k.isFloat ? 0 : BXOR;
            case EQ -> EQ;
            case NE -> NE;
            case LT -> LT;
            case LE -> LE;
            case GT -> GT;
            case GE -> GE;
            default -> 0;
        };
        if (o == 0) return OP_SLOW;
        return k.ordinal() << 8 | (k.isFloat ? C_FLOAT : k == PrimKind.I64 ? C_I64 : k == PrimKind.U64 ? C_U64 : C_NARROW) | o;
    }

    /**
     * What {@link #fastLong} returns to leave an operation to arith. The smallest long is also the right result of a few
     * operations, which arith then works out again.
     */
    static final long UNSURE = Long.MIN_VALUE;

    /** x op y, an integer, by the fast path of plan f (of class C_I64, C_U64, C_NARROW, C_SHL or C_SHR), or UNSURE. */
    static long fastLong(int f, long x, long y) {
        return switch (f & CLASS) {
            case C_I64 -> fastI64(f & 15, x, y);
            case C_NARROW -> fastNarrow(f, x, y);
            case C_U64 -> fastU64(f & 15, x, y);
            case C_SHL -> fastShift(f, true, x, y);
            case C_SHR -> fastShift(f, false, x, y);
            default -> UNSURE;
        };
    }

    /**
     * x << n or x >> n of the kind of plan f, as IntOps.shl and IntOps.shr work them out, for an amount from 0 to one
     * less than the width; UNSURE for any other, which traps in arith. A u64 amount past the largest long is negative
     * here, so it is left to arith too.
     */
    private static long fastShift(int f, boolean left, long x, long n) {
        int k = f >>> 8;
        int bits = BITS[k];
        if (n < 0 || n >= bits) return UNSURE;
        int s = (int) n;
        if (!left) return MIN[k] < 0 ? x >> s : x >>> s;
        long r = x << s;
        if (bits == 64) return r;
        return MIN[k] < 0 ? (r << (64 - bits)) >> (64 - bits) : r & MAX[k];
    }

    private static long fastI64(int op, long x, long y) {
        switch (op) {
            case ADD: {
                long r = x + y;
                return ((x ^ r) & (y ^ r)) < 0 ? UNSURE : r;
            }
            case SUB: {
                long r = x - y;
                return ((x ^ y) & (x ^ r)) < 0 ? UNSURE : r;
            }
            case MUL: {
                long r = x * y;
                long hi = Math.multiplyHigh(x, y);
                return (hi != 0 || r < 0) && (hi != -1 || r >= 0) ? UNSURE : r;
            }
            case DIV: return y == 0 || (x == Long.MIN_VALUE && y == -1) ? UNSURE : x / y;
            case MOD: return y == 0 ? UNSURE : x % y;
            default: return bits(op, x, y);
        }
    }

    /** As fastI64, for u64: values past the largest long are negative here. */
    private static long fastU64(int op, long x, long y) {
        switch (op) {
            case ADD: {
                long r = x + y;
                return Long.compareUnsigned(r, x) < 0 ? UNSURE : r;
            }
            case SUB: return Long.compareUnsigned(x, y) < 0 ? UNSURE : x - y;
            case MUL: return Math.unsignedMultiplyHigh(x, y) != 0 ? UNSURE : x * y;
            case DIV: return y == 0 ? UNSURE : Long.divideUnsigned(x, y);
            case MOD: return y == 0 ? UNSURE : Long.remainderUnsigned(x, y);
            default: return bits(op, x, y);
        }
    }

    /** Values of the kinds narrower than 64 bits are exact in a long, so the result is the long's, if it is in range. */
    private static long fastNarrow(int f, long x, long y) {
        int op = f & 15;
        long r;
        switch (op) {
            case ADD: r = x + y; break;
            case SUB: r = x - y; break;
            case MUL: r = x * y; break;
            case DIV: if (y == 0) return UNSURE; r = x / y; break;
            case MOD: return y == 0 ? UNSURE : x % y;
            default: return bits(op, x, y);
        }
        int k = f >>> 8;
        return r < MIN[k] || r > MAX[k] ? UNSURE : r;
    }

    private static long bits(int op, long x, long y) {
        return switch (op) {
            case BAND -> x & y;
            case BOR -> x | y;
            case BXOR -> x ^ y;
            default -> UNSURE;
        };
    }

    /** Whether x op y, for a comparison of integers as signed longs. */
    private static boolean order(int op, long x, long y) {
        return switch (op) {
            case EQ -> x == y;
            case NE -> x != y;
            case LT -> x < y;
            case LE -> x <= y;
            case GT -> x > y;
            case GE -> x >= y;
            default -> throw new IllegalStateException("not a comparison");
        };
    }

    /** Whether x op y, for a comparison of floats: with a nan, only != holds. */
    private static boolean order(int op, double x, double y) {
        return switch (op) {
            case EQ -> x == y;
            case NE -> x != y;
            case LT -> x < y;
            case LE -> x <= y;
            case GT -> x > y;
            case GE -> x >= y;
            default -> throw new IllegalStateException("not a comparison");
        };
    }

    private static double fastFloat(int f, double x, double y) {
        double v = switch (f & 15) {
            case ADD -> x + y;
            case SUB -> x - y;
            case MUL -> x * y;
            case DIV -> x / y;
            default -> throw new IllegalStateException("not float arithmetic");
        };
        return KINDS[f >>> 8] == PrimKind.F32 ? (double) (float) v : v;
    }

    /**
     * The text fixed, pad_left or pad_right made: as it is when it is written out (see {@link Call#asText}),
     * otherwise a str of the capacity of where it is stored, which it must fit.
     */
    StrV text(Call c, byte[] bytes) {
        meter.bytes(bytes.length);
        if (c.asText) return new StrV(bytes, bytes.length);
        int cap = ((Type.Str) c.type).cap();
        if (bytes.length > cap) {
            String what = c.fstring ? "the f-string" : c.name;
            throw new Trap(Code.R0004, c.span, what + " needs " + bytes.length + " bytes, more than str capacity " + cap,
                TrapHints.resultText(what));
        }
        meter.bytes(cap);
        return new StrV(bytes, bytes.length, cap);
    }

    private boolean compare(Binary b, Object l, Object r) {
        Type t = b.left.type;
        if (l instanceof Long x && r instanceof Long y && t instanceof Type.Prim p) {
            // Two integers, the commonest comparison: no need to go through equal or compare for their type.
            long a = x;
            long c = y;
            return switch (b.op) {
                case EQ -> a == c;
                case NE -> a != c;
                case LT -> p.kind() == PrimKind.U64 ? Long.compareUnsigned(a, c) < 0 : a < c;
                case LE -> p.kind() == PrimKind.U64 ? Long.compareUnsigned(a, c) <= 0 : a <= c;
                case GT -> p.kind() == PrimKind.U64 ? Long.compareUnsigned(a, c) > 0 : a > c;
                default -> p.kind() == PrimKind.U64 ? Long.compareUnsigned(a, c) >= 0 : a >= c;
            };
        }
        if (b.op.isEquality()) return Values.equal(l, r, t, meter) == (b.op == BinOp.EQ);
        if (Type.isFloat(t)) {
            double x = (Double) l;
            double y = (Double) r;
            return switch (b.op) {
                case LT -> x < y;
                case LE -> x <= y;
                case GT -> x > y;
                default -> x >= y;
            };
        }
        // A number by value; a value of any other type in the order of sort.
        int c = t instanceof Type.Prim p && p.kind() != PrimKind.BOOL ? IntOps.compareAny(Type.kind(t), l, r)
            : Stdlib.compare(l, r, t, meter);
        return switch (b.op) {
            case LT -> c < 0;
            case LE -> c <= 0;
            case GT -> c > 0;
            default -> c >= 0;
        };
    }

    /** l op r; {@code right} is the expression of r, which a division by zero names, or null. */
    Object arith(BinOp op, PrimKind k, PrimKind rk, Object l, Object r, Span at, Expr right) {
        if (k.isFloat) {
            double x = (Double) l;
            double y = (Double) r;
            double v = switch (op) {
                case ADD -> x + y;
                case SUB -> x - y;
                case MUL -> x * y;
                case DIV -> x / y;
                default -> throw new IllegalStateException(op.name());
            };
            return k == PrimKind.F32 ? (double) (float) v : v;
        }
        if (k.wide()) {
            java.math.BigInteger x = (java.math.BigInteger) l;
            if ((op == BinOp.DIV || op == BinOp.MOD) && ((java.math.BigInteger) r).signum() == 0) {
                throw new Trap(Code.R0002, at, op == BinOp.DIV ? "division by zero" : "remainder by zero",
                    TrapHints.divisionByZero(right == null ? null : text(right.span)));
            }
            return IntOps.wide(op, k, rk, x, r, at);
        }
        if (r instanceof java.math.BigInteger n) {
            // A shift of a narrower integer by an i128 or u128 amount: in range, the amount fits a long.
            if (n.signum() < 0 || n.compareTo(java.math.BigInteger.valueOf(k.bits)) >= 0) {
                throw new Trap(Code.R0012, at, "shift amount " + n + " is out of range for " + k.name + " (must be 0.."
                    + (k.bits - 1) + ")");
            }
            r = n.longValue();
            rk = PrimKind.I64;
        }
        long x = (Long) l;
        long y = (Long) r;
        if (y == 0 && (op == BinOp.DIV || op == BinOp.MOD)) {
            throw new Trap(Code.R0002, at, op == BinOp.DIV ? "division by zero" : "remainder by zero",
                TrapHints.divisionByZero(right == null ? null : text(right.span)));
        }
        return switch (op) {
            case ADD -> IntOps.add(k, x, y, at);
            case SUB -> IntOps.sub(k, x, y, at);
            case MUL -> IntOps.mul(k, x, y, at);
            case DIV -> IntOps.div(k, x, y, at);
            case MOD -> IntOps.rem(k, x, y, at);
            case BAND -> x & y;
            case BOR -> x | y;
            case BXOR -> x ^ y;
            case SHL -> IntOps.shl(k, rk, x, y, at);
            case SHR -> IntOps.shr(k, rk, x, y, at);
            default -> throw new IllegalStateException(op.name());
        };
    }

    /**
     * `str[N](s)` or `list[T; N](xs)`: a new value of capacity N holding v's bytes or (copies of its)
     * elements, or R0004 if v is longer. Only what v holds is copied, not the rest of its capacity.
     */
    private Object resize(Resize r, Object v) {
        if (!(v instanceof StrV) && !(v instanceof ListV)) {
            // str[N](x) of a number or bool: its text, as print writes it.
            int cap = Type.capacity(r.type);
            meter.bytes(cap);
            StrV s = StrV.empty(cap);
            StrSink part = new StrSink(s);
            Format.format(part, v, r.arg.type, false, meter);
            if (part.count > cap) {
                throw new Trap(Code.R0004, r.span, "a str of " + part.count + " bytes does not fit in " + r.type,
                    TrapHints.numberText(r.type.toString(), v instanceof Double));
            }
            s.len = (int) part.count;
            return s;
        }
        int n = length(v);
        int cap = Type.capacity(r.type);
        if (n > cap) {
            String what = v instanceof StrV ? n + " bytes" : n + " elements";
            throw new Trap(Code.R0004, r.span, "a " + (v instanceof StrV ? "str" : "list") + " of " + what
                + " does not fit in " + r.type, TrapHints.narrow(r.type.toString(), cap, v instanceof StrV, text(r.arg.span)));
        }
        if (v instanceof StrV s) {
            meter.bytes(cap);
            return StrV.of(s.b, n, cap);
        }
        ListV l = (ListV) v;
        meter.slots(cap);
        meter.elements(n);
        Object[] items = new Object[cap];
        for (int i = 0; i < n; i++) items[i] = Values.copy(l.items[i], meter);
        return new ListV(items, n);
    }

    Object convert(Convert c, Object v) {
        if (v instanceof StrV s) {
            // Not a ?: expression, which would turn the long of an integer into a double.
            if (c.target.isFloat) return Stdlib.parseFloat(s, c.span, meter);
            return Stdlib.parseInt(s, c.target, c.span, meter);
        }
        PrimKind from = Type.kind(c.arg.type);
        PrimKind to = c.target;
        if (from == to) return v;
        if (from == PrimKind.BOOL) return to.wide() ? (Object) java.math.BigInteger.valueOf((Boolean) v ? 1 : 0) : (Boolean) v ? 1L : 0L;
        if (from.isFloat) {
            double d = (Double) v;
            if (to == PrimKind.F64) return d;
            if (to == PrimKind.F32) return (double) (float) d;
            if (to.wide()) return IntOps.fromDoubleWide(d, to, c.span);
            return IntOps.fromDouble(d, to, c.span);
        }
        if (from.wide() || to.wide()) {
            if (to == PrimKind.F64) return IntOps.big(from, v).doubleValue();
            if (to == PrimKind.F32) return (double) IntOps.big(from, v).floatValue();
            return IntOps.convertAny(from, to, v, c.span);
        }
        long n = (Long) v;
        if (to == PrimKind.F64) return IntOps.toDouble(from, n);
        if (to == PrimKind.F32) return (double) IntOps.toFloat(from, n);
        return IntOps.convertInt(from, to, n, c.span);
    }

    // =================================================================== builtins

    /** The function value that the builtin being run was given in a variable (see {@link Call#fnArgLocal}). */
    FnDecl fnArgValue;

    /** The builtins: what each one does when it is called (the checker's BuiltinCalls checks them, the C backend's compiles them). */
    private final BuiltinCalls builtins = new BuiltinCalls(this);

    private Object builtin(Call c, Object[] slots) {
        if (!AUDIT) return runBuiltin(c, slots);
        long before = meter.spent();
        Object result = runBuiltin(c, slots);
        audit(c.name + "()", c.maxUnits, meter.spent() - before, c.span);
        return result;
    }

    private Object runBuiltin(Call c, Object[] slots) {
        if (c.fnArg != null && c.fnArg.closure != null) {
            for (Arg a : c.args) if (a.expr() instanceof Lambda l) capture(l, slots);
        }
        if (c.fnArgLocal == null) return builtins.runBuiltin(c, slots);
        FnDecl saved = fnArgValue;
        fnArgValue = (FnDecl) local(c.fnArgLocal, slots);
        try {
            return builtins.runBuiltin(c, slots);
        } finally {
            fnArgValue = saved;
        }
    }

    /**
     * `e?` meeting an Option.None or a Result.Err, on its way out of the function, which {@link #invoke} returns: thrown
     * from inside an expression, which statements do not return from.
     */
    private static final class Escape extends RuntimeException {
        final transient Object value;

        Escape(Object value) {
            super(null, null, false, false);
            this.value = value;
        }
    }

    /** `e?`: the value in the Option or Result e, or its Option.None or Result.Err returned from the function. */
    private Object tryValue(Try t, Object[] slots) {
        EnumV e = (EnumV) eval(t.inner, slots);
        boolean copy = stored(t.inner);
        if (succeeded(t.inner.type, e)) return copy ? Values.copy(e.payload[0], meter) : e.payload[0];
        Variant fail = ((Type.EnumT) t.ret).decl().variants.get(e.payload.length == 0 ? 0 : 1);
        if (fail.payload.isEmpty()) throw new Escape(new EnumV(fail.index, new Object[0]));
        Object err = copy ? Values.copy(e.payload[0], meter) : e.payload[0];
        throw new Escape(new EnumV(fail.index, new Object[] {Values.coerce(err, fail.payload.get(0), meter)}));
    }

    /** Whether e, an Option or Result (of type t), is Option.Some or Result.Ok. */
    public static boolean succeeded(Type t, EnumV e) {
        String name = ((Type.EnumT) t).decl().variants.get(e.tag).name;
        return name.equals("Some") || name.equals("Ok");
    }

}
