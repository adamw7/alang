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
    private final Meter meter;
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

    /** print() formats into this fixed buffer, which goes to {@link #out} whenever it fills up. */
    private final class PrintSink implements ByteSink {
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

    private final PrintSink printSink = new PrintSink();
    /** While a test written `prints "..."` runs: what it prints, which is compared with that text when it ends. */
    private ByteArrayOutputStream recording;

    /**
     * append() formats into the target's spare capacity. Bytes past the capacity are only counted, so
     * an append that does not fit is reported with its full length without its text being built.
     */
    private static final class StrSink implements ByteSink {
        private final byte[] dest;
        private int pos;
        long count;

        StrSink(byte[] dest, int start) {
            this.dest = dest;
            this.pos = start;
        }

        @Override
        public void write(int b) {
            if (pos < dest.length) dest[pos++] = (byte) b;
            count++;
        }

        @Override
        public void write(byte[] b, int off, int n) {
            int k = Math.min(n, dest.length - pos);
            if (k > 0) {
                System.arraycopy(b, off, dest, pos, k);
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
            args[0] = new StrV(Arrays.copyOf(input, cap), input.length);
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
            execBlock(t.body, slots);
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

    private String text(Span s) {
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
    private Object invokeIn(FnDecl f, Object[] slots, Span site) {
        callStack.push(new Frame(f, site, slots));
        for (int k = 0, n = f.requires.size(); k < n; k++) {
            Expr r = f.requires.get(k);
            if (!(Boolean) eval(r, slots)) {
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
            if (!(Boolean) eval(e, slots)) {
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
        List<Stmt> stmts = b.stmts();
        for (int k = 0, n = stmts.size(); k < n; k++) {
            int r = exec(stmts.get(k), slots);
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
        return switch (s) {
            case Let l -> {
                slots[l.var.slot] = Values.coerce(owned(l.init, slots), l.var.type, meter);
                if (scoped) {
                    // Names a match in the initializer bound are gone once it has its value.
                    callStack.peek().truncate(callStack.peek().mark);
                    bound(l.var);
                }
                yield NORMAL;
            }
            case Assign a -> {
                assign(a, slots);
                yield NORMAL;
            }
            case Destructure d -> {
                // Matching the pattern binds its names; one that can fail has an else block, which leaves.
                Object v = Values.coerce(owned(d.init, slots), d.init.type, meter);
                if (scoped) callStack.peek().truncate(callStack.peek().mark);
                if (matches(d.pattern, v, slots) || d.elseBlock == null) yield NORMAL;
                int r = execBlock(d.elseBlock, slots);
                if (r == NORMAL) throw new IllegalStateException("the else block of a let ran to its end");
                yield r;
            }
            case If i -> {
                for (int k = 0; k < i.conds.size(); k++) if ((Boolean) eval(i.conds.get(k), slots)) yield execBlock(i.blocks.get(k), slots);
                yield i.elseBlock != null ? execBlock(i.elseBlock, slots) : NORMAL;
            }
            case While w -> whileLoop(w, slots);
            case For f -> f.isRange() ? rangeLoop(f, slots) : eachLoop(f, slots);
            case Match m -> match(m, slots);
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
            case Return r -> {
                retVal = r.value == null ? null : owned(r.value, slots);
                yield RETURN;
            }
            case Assert a -> {
                assertStmt(a, slots);
                yield NORMAL;
            }
            case ExprStmt e -> {
                eval(e.expr, slots);
                yield NORMAL;
            }
        };
    }

    private void assign(Assign a, Object[] slots) {
        Type t = a.target.type;
        if (a.op == null) {
            Object v = Values.coerce(owned(a.value, slots), t, meter);
            if (a.target instanceof Index ix && ix.target.type instanceof Type.MapT mt) {
                // m[k] = v adds k when it is new: the one place where k need not be in the map yet.
                MapV m = (MapV) ref(ix.target, slots).get();
                Object key = Values.coerce(owned(ix.index, slots), mt.key(), meter);
                Stdlib.mapPut(m, key, v, mt.key(), ix.span, meter);
                return;
            }
            if (a.target instanceof Name n && !n.local.byRef) {
                slots[n.local.slot] = v;
                return;
            }
            ref(a.target, slots).set(v);
            return;
        }
        Object rhs = eval(a.value, slots);
        int f = a.runtimePlan(PLANS[a.op.ordinal()]);
        if (a.target instanceof Name n && !n.local.byRef) {
            // A variable of the function's own, the commonest target: no Ref to make.
            int slot = n.local.slot;
            Object v = fast(f, slots[slot], rhs);
            slots[slot] = v != null ? v : arith(a.op, Type.kind(t), Type.kind(a.value.type), slots[slot], rhs, a.span, a.value);
            return;
        }
        Ref r = ref(a.target, slots);
        Object old = r.get();
        Object v = fast(f, old, rhs);
        r.set(v != null ? v : arith(a.op, Type.kind(t), Type.kind(a.value.type), old, rhs, a.span, a.value));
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
        while (w.pattern == null ? (Boolean) eval(w.cond, slots)
            : matches(w.pattern, eval(w.cond, slots), slots) && (w.guard == null || (Boolean) eval(w.guard, slots))) {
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
        long from = (Long) eval(f.from, slots);
        long to = (Long) eval(f.to, slots);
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
        StrV piece = new StrV(new byte[((Type.Str) src.type).cap()], 0);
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
            System.arraycopy(s.b, start, piece.b, 0, piece.len);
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
                byte[] b = new byte[cap];
                System.arraycopy(str.b, pos, b, 0, len);
                piece = new StrV(b, len);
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
    private static Object element(Object coll, int i) {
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
            if (matches(arm.pattern(), v, slots) && (arm.guard() == null || (Boolean) eval(arm.guard(), slots))) {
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
        if (!(Boolean) eval(c, slots)) throw new Trap(Code.R0005, a.span, assertMessage(a).toByteArray());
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

    private static byte[] utf8(String s) {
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

    private Ref ref(Expr place, Object[] slots) {
        return switch (place) {
            case Name n -> {
                if (n.local.byRef) yield (Ref) slots[n.local.slot];
                yield new SlotRef(slots, n.local.slot);
            }
            case FieldAccess f -> {
                StructV sv = (StructV) ref(f.target, slots).get();
                yield new SlotRef(sv.fields, f.fieldIndex);
            }
            case Index ix -> {
                Object container = ref(ix.target, slots).get();
                if (ix.target.type instanceof Type.MapT mt) {
                    // m[k] as a place is the value k has, so k must be there (R0003), as when it is read; it is looked up
                    // now, where the place is evaluated. Only `m[k] = v` adds a key (see assign). Nothing can add or remove
                    // a key while the place is in use: a `mut` argument's map is in no other argument (E0208).
                    MapV m = (MapV) container;
                    yield new SlotRef(m.vals, Stdlib.mapIndex(m, eval(ix.index, slots), mt.key(), ix.span, meter));
                }
                long i = (Long) eval(ix.index, slots);
                yield elementRef(container, i, ix);
            }
            default -> throw new IllegalStateException("not a place");
        };
    }

    /** z, a number of days that date_from_days, format_date or add_months (the builtin c) takes, or a trap (R0013). */
    private static long days(Call c, long z) {
        if (z < Stdlib.MIN_DAYS || z > Stdlib.MAX_DAYS) {
            throw new Trap(Code.R0013, c.span, c.builtin.name + "() needs " + Stdlib.MIN_DAYS + " to " + Stdlib.MAX_DAYS
                + " days, the years 1 to 9999, found " + z);
        }
        return z;
    }

    /** The length of xs, an array or list given to the builtin c, after a trap (R0013) if it is empty. */
    private static int nonEmpty(Call c, Object xs) {
        int n = length(xs);
        if (n == 0) throw new Trap(Code.R0013, c.span, c.builtin.name + "() of an empty " + (xs instanceof ListV ? "list" : "array"));
        return n;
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
    private Object owned(Expr e, Object[] slots) {
        Object v = eval(e, slots);
        return Type.isAggregate(e.type) && stored(e) ? Values.copy(v, meter) : v;
    }

    /**
     * Whether {@code e} evaluates to storage that something else keeps, so that a value taken from it must be copied:
     * a place, or a constant of a file imported under a name (`ns.C`), which is no place, as nothing can assign to it.
     */
    /** A text of secret_eq or hmac_sha256: a str, or the str in a Secret<str[N]>. */
    private static StrV secretText(Object v) {
        return (StrV) (v instanceof StructV s ? s.fields[0] : v);
    }

    private static boolean stored(Expr e) {
        return e.isPlace() || e instanceof FieldAccess f && f.constant != null;
    }

    /** The value of argument i of a builtin call. */
    private Object arg(Call c, int i, Object[] slots) {
        return eval(c.args.get(i).expr(), slots);
    }

    private long num(Call c, int i, Object[] slots) {
        return (Long) arg(c, i, slots);
    }

    private Object eval(Expr e, Object[] slots) {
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

    private Object evalNode(Expr e, Object[] slots) {
        return switch (e) {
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
            // One case for each kind of node, as a guarded case that fails starts the search for a case again.
            case FieldAccess f -> {
                if (f.constant != null) yield constant(f.constant);
                if (f.function != null) yield f.function;
                yield f.variant != null ? new EnumV(f.variant.index, new Object[0])
                    : ((StructV) eval(f.target, slots)).fields[f.fieldIndex];
            }
            case Index ix -> {
                Object container = eval(ix.target, slots);
                if (ix.target.type instanceof Type.MapT mt) {
                    yield Stdlib.mapGet((MapV) container, eval(ix.index, slots), mt.key(), ix.span, meter);
                }
                long i = (Long) eval(ix.index, slots);
                yield elementRef(container, i, ix).get();
            }
            case Call c -> {
                if (c.asExpr != null) yield eval(c.asExpr, slots);
                if (c.builtin != null) yield builtin(c, slots);
                yield c.fn != null ? callUser(c, slots) : callValue((FnDecl) local(c.fnParam, slots), c.args, c.span, slots);
            }
            case CallValue c -> callValue((FnDecl) eval(c.callee, slots), c.args, c.span, slots);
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
                Object v = eval(u.operand, slots);
                yield switch (u.op) {
                    case NOT -> !(Boolean) v;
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
            case IfExpr i -> Values.coerce(owned((Boolean) eval(i.cond, slots) ? i.then : i.otherwise, slots), i.type, meter);
            case MatchExpr m -> {
                Object v = eval(m.subject, slots);
                for (ExprArm arm : m.arms) {
                    if (matches(arm.pattern(), v, slots) && (arm.guard() == null || (Boolean) eval(arm.guard(), slots))) {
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

    private static double round(double d, Type t) {
        return Type.kind(t) == PrimKind.F32 ? (double) (float) d : d;
    }

    private Object callUser(Call c, Object[] slots) {
        FnDecl f = c.fn;
        Object[] args = new Object[f.locals.size()];
        for (int i = 0, n = f.params.size(); i < n; i++) {
            LocalVar p = f.paramVars.get(i);
            Expr a = c.args.get(i).expr();
            // A function given by name is not a value: the instance calls the function it was made for.
            if (p.type instanceof Type.FnT && i < f.fnArgs.size() && f.fnArgs.get(i) != null) continue;
            args[i] = p.byRef ? ref(a, slots) : Values.coerce(eval(a, slots), p.type, meter);
        }
        // What the caller does with the result is charged at the caller's statement, not the callee's last.
        Span caller = meter.at();
        Object result = invokeIn(f, args, c.span);
        meter.at(caller);
        return result;
    }

    /** The value of a local variable: what its slot holds, or for one that names storage elsewhere, what that holds. */
    private static Object local(LocalVar v, Object[] slots) {
        Object o = slots[v.slot];
        return v.byRef ? ((Ref) o).get() : o;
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
        if (f == OP_AND) return (Boolean) eval(b.left, slots) && (Boolean) eval(b.right, slots);
        if (f == OP_OR) return (Boolean) eval(b.left, slots) || (Boolean) eval(b.right, slots);
        Object l = eval(b.left, slots);
        Object r = eval(b.right, slots);
        Object v = fast(f, l, r);
        if (v != null) return v;
        if (b.op.isEquality() || b.op.isOrdering()) return compare(b, l, r);
        return arith(b.op, Type.kind(b.left.type), Type.kind(b.right.type), l, r, b.span, b.right);
    }

    /*
     * The fast path of the commonest operators. A binary operation and a compound assignment keep, as their node's
     * runtimePlan, how their operator runs: worked out on its first run from the operator and the kinds of its
     * operands, as (kind << 8) | (class << 4) | operator. For two integers of the same kind (i64, or one narrower
     * than 64 bits) or two floats of the same kind, fast() works out the result in a few instructions; it returns
     * null whenever it cannot be sure of it (an overflow, a division by zero, ...), and arith or compare then runs
     * the operation as before, trapping as they do. A shift, a u64, an i128 or u128, a bool and anything else run
     * there too. The results, and the steps a run counts, are the same either way.
     */
    private static final int OP_SLOW = 1;
    private static final int OP_AND = 2;
    private static final int OP_OR = 3;
    private static final int C_I64 = 1 << 4;
    private static final int C_NARROW = 2 << 4;
    private static final int C_FLOAT = 3 << 4;
    private static final int ADD = 1, SUB = 2, MUL = 3, DIV = 4, MOD = 5, BAND = 6, BOR = 7, BXOR = 8, EQ = 9,
        NE = 10, LT = 11, LE = 12, GT = 13, GE = 14;
    private static final PrimKind[] KINDS = PrimKind.values();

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
    private static int classify(BinOp op, PrimKind k, PrimKind rk) {
        if (op == BinOp.AND) return OP_AND;
        if (op == BinOp.OR) return OP_OR;
        if (k == null || k != rk || k == PrimKind.BOOL || k.wide() || k == PrimKind.U64) return OP_SLOW;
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
        return k.ordinal() << 8 | (k.isFloat ? C_FLOAT : k == PrimKind.I64 ? C_I64 : C_NARROW) | o;
    }

    /** l op r by the fast path of plan f, or null to leave it to arith or compare. */
    private static Object fast(int f, Object l, Object r) {
        return switch (f & 0xF0) {
            case C_I64 -> fastI64(f & 15, (Long) l, (Long) r);
            case C_NARROW -> fastNarrow(f, (Long) l, (Long) r);
            case C_FLOAT -> fastFloat(f, (Double) l, (Double) r);
            default -> null;
        };
    }

    private static Object fastI64(int op, long x, long y) {
        switch (op) {
            case ADD: {
                long r = x + y;
                return ((x ^ r) & (y ^ r)) < 0 ? null : (Object) r;
            }
            case SUB: {
                long r = x - y;
                return ((x ^ y) & (x ^ r)) < 0 ? null : (Object) r;
            }
            case MUL: {
                long r = x * y;
                long hi = Math.multiplyHigh(x, y);
                return (hi != 0 || r < 0) && (hi != -1 || r >= 0) ? null : (Object) r;
            }
            case DIV: return y == 0 || (x == Long.MIN_VALUE && y == -1) ? null : (Object) (x / y);
            case MOD: return y == 0 ? null : (Object) (x % y);
            default: return bitsOrOrder(op, x, y);
        }
    }

    /** Values of the kinds narrower than 64 bits are exact in a long, so the result is the long's, if it is in range. */
    private static Object fastNarrow(int f, long x, long y) {
        int op = f & 15;
        long r;
        switch (op) {
            case ADD: r = x + y; break;
            case SUB: r = x - y; break;
            case MUL: r = x * y; break;
            case DIV: if (y == 0) return null; r = x / y; break;
            case MOD: return y == 0 ? null : (Object) (x % y);
            default: return bitsOrOrder(op, x, y);
        }
        PrimKind k = KINDS[f >>> 8];
        return r < IntOps.minValue(k) || r > IntOps.maxValue(k) ? null : (Object) r;
    }

    /** x op y for &, |, ^ and the comparisons, of integers other than u64, which compare as signed longs. */
    private static Object bitsOrOrder(int op, long x, long y) {
        return switch (op) {
            case BAND -> (Object) (x & y);
            case BOR -> (Object) (x | y);
            case BXOR -> (Object) (x ^ y);
            case EQ -> x == y;
            case NE -> x != y;
            case LT -> x < y;
            case LE -> x <= y;
            case GT -> x > y;
            case GE -> x >= y;
            default -> null;
        };
    }

    private static Object fastFloat(int f, double x, double y) {
        double v;
        switch (f & 15) {
            case ADD: v = x + y; break;
            case SUB: v = x - y; break;
            case MUL: v = x * y; break;
            case DIV: v = x / y; break;
            case EQ: return x == y;
            case NE: return !(x == y);
            case LT: return x < y;
            case LE: return x <= y;
            case GT: return x > y;
            case GE: return x >= y;
            default: return null;
        }
        return KINDS[f >>> 8] == PrimKind.F32 ? (double) (float) v : v;
    }

    /**
     * Whether the integer {@code v} of kind {@code k} is between 0 and {@code max}; a u64 above 2^63 is negative
     * as a long, and so out of range too.
     */
    private static boolean inRange(PrimKind k, long v, long max) {
        return v >= 0 && v <= max;
    }

    /**
     * The text fixed, pad_left or pad_right made: as it is when it is written out (see {@link Call#asText}),
     * otherwise a str of the capacity of where it is stored, which it must fit.
     */
    /** The base of to_base or parse_i64, 2 to 36; traps (R0013) otherwise. */
    private static int radix(Call c, Type t, long base) {
        PrimKind k = Type.kind(t);
        if (!inRange(k, base, 36) || base < 2) {
            throw new Trap(Code.R0013, c.span, c.name + "() needs a base of 2 to 36, found " + IntOps.toString(k, base));
        }
        return (int) base;
    }

    /** The compiled pattern of a regular expression builtin; traps (R0013) if it is not valid. */
    private Regex.Program regex(Call c, StrV p) {
        try {
            meter.bytes(p.len);
            return Regex.compile(p.b, p.len);
        } catch (Regex.BadPattern e) {
            throw new Trap(Code.R0013, c.span, c.name + "() pattern is not valid: " + e.getMessage() + " at byte " + e.at);
        }
    }

    /** Writes n bytes of src at need in out, as many as fit, and returns need + n: the length of all the text. */
    private static long put(byte[] out, long need, byte[] src, int from, int n) {
        for (int i = 0; i < n && need + i < out.length; i++) out[(int) need + i] = src[from + i];
        return need + n;
    }

    private StrV text(Call c, byte[] bytes) {
        meter.bytes(bytes.length);
        if (c.asText) return new StrV(bytes, bytes.length);
        int cap = ((Type.Str) c.type).cap();
        if (bytes.length > cap) {
            throw new Trap(Code.R0004, c.span, c.name + " needs " + bytes.length + " bytes, more than str capacity " + cap,
                TrapHints.resultText(c.name));
        }
        meter.bytes(cap);
        return new StrV(Arrays.copyOf(bytes, cap), bytes.length);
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
    private Object arith(BinOp op, PrimKind k, PrimKind rk, Object l, Object r, Span at, Expr right) {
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
            StrV s = new StrV(new byte[cap], 0);
            StrSink part = new StrSink(s.b, 0);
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
            return new StrV(Arrays.copyOf(s.b, cap), n);
        }
        ListV l = (ListV) v;
        meter.slots(cap);
        meter.elements(n);
        Object[] items = new Object[cap];
        for (int i = 0; i < n; i++) items[i] = Values.copy(l.items[i], meter);
        return new ListV(items, n);
    }

    private Object convert(Convert c, Object v) {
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
    private FnDecl fnArgValue;

    private Object builtin(Call c, Object[] slots) {
        if (c.fnArgLocal == null) return runBuiltin(c, slots);
        FnDecl saved = fnArgValue;
        fnArgValue = (FnDecl) local(c.fnArgLocal, slots);
        try {
            return runBuiltin(c, slots);
        } finally {
            fnArgValue = saved;
        }
    }

    /*
     * The builtins are run by one switch, cut into four methods that pass on what they do not run: HotSpot compiles
     * no method over 8000 bytes of bytecode, so as one method the loops in it would run interpreted, many times slower
     * than the steps they are charged assume (see MeterTest).
     */
    private Object runBuiltin(Call c, Object[] slots) {
        List<Arg> args = c.args;
        return switch (c.builtin) {
            case PRINT -> {
                // Every argument is evaluated before anything is written, so a trap prints nothing; and the line is
                // written whole before the budget applies to its cost.
                Object[] values = new Object[args.size()];
                for (int i = 0; i < values.length; i++) values[i] = eval(args.get(i).expr(), slots);
                meter.hold();
                for (int i = 0; i < values.length; i++) Format.format(printSink, values[i], args.get(i).expr().type, false, meter);
                printSink.write('\n');
                printSink.drain();
                meter.release();
                yield null;
            }
            case LEN -> (long) length(eval(args.get(0).expr(), slots));
            case CAP -> {
                // The capacity is the type's, but the argument is evaluated all the same, as every argument is: cap(xs[9])
                // traps on a bad index, and cap(m[k]) on a missing key, in both backends.
                eval(args.get(0).expr(), slots);
                yield (long) Type.capacity(args.get(0).expr().type);
            }
            case PUSH -> {
                Object container = ref(args.get(0).expr(), slots).get();
                Type elem = Type.elementOf(args.get(0).expr().type);
                Object v = Values.coerce(owned(args.get(1).expr(), slots), elem, meter);
                if (container instanceof DequeV d) {
                    if (d.len == d.items.length) {
                        throw new Trap(Code.R0004, c.span, "push to a full deque (capacity " + d.items.length + ")",
                            TrapHints.pushFull(text(args.get(0).expr().span)));
                    }
                    d.items[d.slot(d.len++)] = v;
                } else if (container instanceof ListV l) {
                    if (l.len == l.items.length) {
                        throw new Trap(Code.R0004, c.span, "push to a full list (capacity " + l.items.length + ")",
                            TrapHints.pushFull(text(args.get(0).expr().span)));
                    }
                    l.items[l.len++] = v;
                } else {
                    StrV s = (StrV) container;
                    if (s.len == s.b.length) {
                        throw new Trap(Code.R0004, c.span, "push to a full str (capacity " + s.b.length + ")",
                            TrapHints.pushFull(text(args.get(0).expr().span)));
                    }
                    s.b[s.len++] = (byte) (long) (Long) v;
                }
                yield null;
            }
            case PUSH_FRONT -> {
                DequeV d = (DequeV) ref(args.get(0).expr(), slots).get();
                Object v = Values.coerce(owned(args.get(1).expr(), slots), Type.elementOf(args.get(0).expr().type), meter);
                if (d.len == d.items.length) {
                    throw new Trap(Code.R0004, c.span, "push_front to a full deque (capacity " + d.items.length + ")",
                        TrapHints.pushFull(text(args.get(0).expr().span)));
                }
                d.head = d.head == 0 ? d.items.length - 1 : d.head - 1;
                d.items[d.head] = v;
                d.len++;
                yield null;
            }
            case POP -> {
                Object container = ref(args.get(0).expr(), slots).get();
                if (container instanceof DequeV d) {
                    if (d.len == 0) {
                        throw new Trap(Code.R0012, c.span, "pop from an empty deque",
                            TrapHints.emptyPop("pop", text(args.get(0).expr().span)));
                    }
                    int at = d.slot(--d.len);
                    Object v = d.items[at];
                    d.items[at] = null;
                    yield v;
                }
                if (container instanceof ListV l) {
                    if (l.len == 0) {
                        throw new Trap(Code.R0012, c.span, "pop from an empty list",
                            TrapHints.emptyPop("pop", text(args.get(0).expr().span)));
                    }
                    Object v = l.items[--l.len];
                    l.items[l.len] = null;
                    yield v;
                }
                StrV s = (StrV) container;
                if (s.len == 0) {
                    throw new Trap(Code.R0012, c.span, "pop from an empty str",
                        TrapHints.emptyPop("pop", text(args.get(0).expr().span)));
                }
                yield (long) (s.b[--s.len] & 0xFF);
            }
            case CLEAR -> {
                Object container = ref(args.get(0).expr(), slots).get();
                if (container instanceof MapV m) {
                    meter.slots(2L * m.keys.length);
                    Arrays.fill(m.keys, null);
                    Arrays.fill(m.vals, null);
                    m.len = 0;
                } else if (container instanceof ListV l) {
                    meter.slots(l.items.length);
                    Arrays.fill(l.items, null);
                    l.len = 0;
                } else if (container instanceof DequeV d) {
                    meter.slots(d.items.length);
                    Arrays.fill(d.items, null);
                    d.head = 0;
                    d.len = 0;
                } else {
                    ((StrV) container).len = 0;
                }
                yield null;
            }
            case APPEND -> {
                Ref target = ref(args.get(0).expr(), slots);
                Object[] values = new Object[args.size()];
                for (int i = 1; i < values.length; i++) values[i] = eval(args.get(i).expr(), slots);
                StrV s = (StrV) target.get();
                for (int i = 1; i < values.length; i++) {
                    // The text goes straight into the spare capacity; only its length is kept beyond that.
                    StrSink part = new StrSink(s.b, s.len);
                    Format.format(part, values[i], args.get(i).expr().type, false, meter);
                    if (part.count > s.b.length - s.len) {
                        throw new Trap(Code.R0004, c.span, "append exceeds str capacity " + s.b.length
                            + " (length " + s.len + ", appending " + part.count + " bytes)",
                            TrapHints.appendFull(text(args.get(0).expr().span)));
                    }
                    s.len += (int) part.count;
                }
                yield null;
            }
            case ABS -> {
                Object v = eval(args.get(0).expr(), slots);
                Type t = c.type;
                if (Type.isFloat(t)) yield Math.abs((Double) v);
                if (v instanceof java.math.BigInteger x) {
                    PrimKind k = Type.kind(t);
                    if (x.equals(k.min()) && k.signed) throw IntOps.overflow(c.span, k, "abs");
                    yield x.abs();
                }
                yield IntOps.abs(Type.kind(t), (Long) v, c.span);
            }
            case MIN, MAX, MIN_INDEX, MAX_INDEX -> {
                if (args.size() == 2) {
                    Object a = eval(args.get(0).expr(), slots);
                    Object b = eval(args.get(1).expr(), slots);
                    yield takesSecond(c.builtin, c.type, a, b) ? b : a;
                }
                Object xs = eval(args.get(0).expr(), slots);
                Object[] items = items(xs);
                int n = nonEmpty(c, xs);
                boolean index = c.builtin == Builtin.MIN_INDEX || c.builtin == Builtin.MAX_INDEX;
                Builtin which = c.builtin == Builtin.MIN || c.builtin == Builtin.MIN_INDEX ? Builtin.MIN : Builtin.MAX;
                Type elem = Type.elementOf(args.get(0).expr().type);
                int best = 0;
                for (int i = 1; i < n; i++) {
                    meter.elements(1);
                    if (takesSecond(which, elem, items[best], items[i])) best = i;
                }
                yield index ? (Object) (long) best : items[best];
            }
            case SUM, PRODUCT, PREFIX_SUMS -> {
                Object xs = eval(args.get(0).expr(), slots);
                Object[] items = items(xs);
                int n = length(xs);
                PrimKind k = Type.kind(Type.elementOf(args.get(0).expr().type));
                boolean sum = c.builtin != Builtin.PRODUCT;
                Object total = k.isFloat ? (Object) (sum ? 0.0 : 1.0) : (Object) (sum ? 0L : 1L);
                Object[] out = c.builtin == Builtin.PREFIX_SUMS ? new Object[items.length] : null;
                if (out != null) meter.slots(items.length);
                for (int i = 0; i < n; i++) {
                    meter.elements(1);
                    total = arith(sum ? BinOp.ADD : BinOp.MUL, k, k, total, items[i], c.span, null);
                    if (out != null) out[i] = total;
                }
                if (out == null) yield total;
                yield xs instanceof ListV ? new ListV(out, n) : new ArrV(out);
            }
            case SQRT, FLOOR, CEIL, ROUND, TRUNC, EXP, LOG, LOG2, LOG10, SIN, COS, TAN, ASIN, ACOS, ATAN -> {
                double d = (Double) eval(args.get(0).expr(), slots);
                meter.units(Meter.FLOAT_MATH);
                double r = switch (c.builtin) {
                    case SQRT -> Math.sqrt(d);
                    case FLOOR -> Math.floor(d);
                    case CEIL -> Math.ceil(d);
                    case ROUND -> Stdlib.round(d);
                    case EXP -> FloatMath.exp(d);
                    case LOG -> FloatMath.log(d);
                    case LOG2 -> FloatMath.log2(d);
                    case LOG10 -> FloatMath.log10(d);
                    case SIN -> FloatMath.sin(d);
                    case COS -> FloatMath.cos(d);
                    case TAN -> FloatMath.tan(d);
                    case ASIN -> FloatMath.asin(d);
                    case ACOS -> FloatMath.acos(d);
                    case ATAN -> FloatMath.atan(d);
                    default -> Stdlib.trunc(d);
                };
                yield round(r, c.type);
            }
            case ATAN2 -> {
                double y = (Double) eval(args.get(0).expr(), slots);
                double x = (Double) eval(args.get(1).expr(), slots);
                meter.units(Meter.FLOAT_MATH);
                yield round(FloatMath.atan2(y, x), c.type);
            }
            case IS_NAN, IS_FINITE -> {
                double d = (Double) eval(args.get(0).expr(), slots);
                yield c.builtin == Builtin.IS_NAN ? Double.isNaN(d) : Double.isFinite(d);
            }
            case CLAMP -> Stdlib.clamp(c.type, arg(c, 0, slots), arg(c, 1, slots), arg(c, 2, slots), c.span);
            case POW -> {
                if (Type.isFloat(c.type)) {
                    double x = (Double) eval(args.get(0).expr(), slots);
                    double n = (Double) eval(args.get(1).expr(), slots);
                    meter.units(Meter.FLOAT_MATH);
                    yield round(FloatMath.pow(x, n), c.type);
                }
                yield Stdlib.pow(Type.kind(c.type), num(c, 0, slots), Type.kind(args.get(1).expr().type), num(c, 1, slots), c.span);
            }
            case GCD, LCM -> {
                long a = (Long) eval(args.get(0).expr(), slots);
                long b = (Long) eval(args.get(1).expr(), slots);
                PrimKind k = Type.kind(c.type);
                yield c.builtin == Builtin.GCD ? Stdlib.gcd(k, a, b, c.span) : Stdlib.lcm(k, a, b, c.span);
            }
            case WRAPPING_ADD, WRAPPING_SUB, WRAPPING_MUL, SATURATING_ADD, SATURATING_SUB, SATURATING_MUL ->
                Stdlib.wrapOrSaturate(c.builtin, Type.kind(c.type), num(c, 0, slots), num(c, 1, slots));
            case ISQRT -> {
                long a = (Long) eval(args.get(0).expr(), slots);
                PrimKind k = Type.kind(c.type);
                if (k.signed && a < 0) throw new Trap(Code.R0013, c.span, "isqrt() needs a number >= 0, found " + IntOps.toString(k, a));
                yield Stdlib.isqrt(a);
            }
            case COUNT_ONES, LEADING_ZEROS, TRAILING_ZEROS -> Stdlib.bits(c.builtin, Type.kind(args.get(0).expr().type), num(c, 0, slots));
            case ROTL, ROTR -> {
                yield Stdlib.rotate(c.builtin == Builtin.ROTL, Type.kind(c.type), num(c, 0, slots), Type.kind(args.get(1).expr().type),
                    num(c, 1, slots));
            }
            case CHECKED_ADD, CHECKED_SUB, CHECKED_MUL -> {
                long a = (Long) eval(args.get(0).expr(), slots);
                long b = (Long) eval(args.get(1).expr(), slots);
                Long r = Stdlib.checked(c.builtin, Type.kind(args.get(0).expr().type), a, b);
                yield option(r);
            }
            case REM_EUCLID, DIV_EUCLID -> {
                long a = (Long) eval(args.get(0).expr(), slots);
                long m = (Long) eval(args.get(1).expr(), slots);
                PrimKind k = Type.kind(c.type);
                yield c.builtin == Builtin.REM_EUCLID ? Stdlib.remEuclid(k, a, m, c.span) : Stdlib.divEuclid(k, a, m, c.span);
            }
            case MUL_MOD -> Stdlib.mulMod(Type.kind(c.type), num(c, 0, slots), num(c, 1, slots), num(c, 2, slots), c.span);
            case PARSE_I64 -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                if (args.size() == 1) yield option(Stdlib.parseIntOrNull(s, meter));
                long base = (Long) eval(args.get(1).expr(), slots);
                int radix = radix(c, args.get(1).expr().type, base);
                yield option(Stdlib.parseIntOrNull(s, radix, meter));
            }
            case PARSE_F64 -> option(Stdlib.parseFloatOrNull((StrV) eval(args.get(0).expr(), slots), meter));
            case ANY, ALL, COUNT_IF, FIND_INDEX -> {
                Object xs = eval(args.get(0).expr(), slots);
                Object[] items = items(xs);
                int n = length(xs);
                long count = 0;
                for (int i = 0; i < n; i++) {
                    meter.elements(1);
                    boolean yes = test(c, items[i]);
                    switch (c.builtin) {
                        case ANY -> {
                            if (yes) yield true;
                        }
                        case ALL -> {
                            if (!yes) yield false;
                        }
                        case FIND_INDEX -> {
                            if (yes) yield (long) i;
                        }
                        default -> {
                            if (yes) count++;
                        }
                    }
                }
                yield switch (c.builtin) {
                    case ANY -> false;
                    case ALL -> true;
                    case FIND_INDEX -> -1L;
                    default -> count;
                };
            }
            case RETAIN -> {
                ListV l = (ListV) ref(args.get(0).expr(), slots).get();
                int w = 0;
                for (int i = 0; i < l.len; i++) {
                    meter.elements(1);
                    if (test(c, l.items[i])) l.items[w++] = l.items[i];
                }
                Arrays.fill(l.items, w, l.len, null);
                l.len = w;
                yield null;
            }
            case SORT_BY, SORT_BY_KEY -> {
                Object xs = ref(args.get(0).expr(), slots).get();
                Object[] items = items(xs);
                int n = length(xs);
                Type key = c.builtin == Builtin.SORT_BY_KEY ? c.fnArgResult() : null;
                // A binary insertion sort, as the C backend's: each element goes after every one it does not come
                // before, so equal ones keep their order; before is called in the same order in both. sort_by_key puts x
                // before y when key(x) comes before key(y): key(x) once per element, and key(items[mid]) at each probe.
                for (int i = 1; i < n; i++) {
                    Object x = items[i];
                    Object kx = key != null ? apply(c, x) : null;
                    int lo = 0;
                    int hi = i;
                    while (lo < hi) {
                        int mid = lo + (hi - lo) / 2;
                        meter.elements(1);
                        if (key != null ? Stdlib.compare(kx, apply(c, items[mid]), key, meter) < 0 : test(c, x, items[mid])) hi = mid;
                        else lo = mid + 1;
                    }
                    if (lo < i) {
                        meter.elements(i - lo);
                        System.arraycopy(items, lo, items, lo + 1, i - lo);
                        items[lo] = x;
                    }
                }
                yield null;
            }
            case HEAP_PUSH -> {
                ListV l = (ListV) ref(args.get(0).expr(), slots).get();
                Type elem = ((Type.ListT) args.get(0).expr().type).elem();
                Object v = Values.coerce(owned(args.get(1).expr(), slots), elem, meter);
                if (l.len == l.items.length) {
                    throw new Trap(Code.R0004, c.span, "push to a full list (capacity " + l.items.length + ")",
                        TrapHints.pushFull(text(args.get(0).expr().span)));
                }
                int i = l.len++;
                l.items[i] = v;
                while (i > 0) {
                    int parent = (i - 1) / 2;
                    if (!heapBefore(c, l.items[i], l.items[parent], elem)) break;
                    Stdlib.exchange(l, i, parent);
                    i = parent;
                }
                yield null;
            }
            case HEAP_POP -> {
                ListV l = (ListV) ref(args.get(0).expr(), slots).get();
                Type elem = ((Type.ListT) args.get(0).expr().type).elem();
                if (l.len == 0) {
                    throw new Trap(Code.R0012, c.span, "pop from an empty list",
                        TrapHints.emptyPop("heap_pop", text(args.get(0).expr().span)));
                }
                Object top = l.items[0];
                l.len--;
                l.items[0] = l.items[l.len];
                l.items[l.len] = null;
                int i = 0;
                while (true) {
                    int child = 2 * i + 1;
                    if (child >= l.len) break;
                    if (child + 1 < l.len && heapBefore(c, l.items[child + 1], l.items[child], elem)) child++;
                    if (!heapBefore(c, l.items[child], l.items[i], elem)) break;
                    Stdlib.exchange(l, i, child);
                    i = child;
                }
                yield top;
            }
            default -> runBuiltin2(c, slots);
        };
    }

    private Object runBuiltin2(Call c, Object[] slots) {
        List<Arg> args = c.args;
        return switch (c.builtin) {
            case IS_DIGIT, IS_ALPHA, IS_ALNUM, IS_SPACE, IS_UPPER, IS_LOWER, IS_HEX_DIGIT, IS_PUNCT -> {
                long ch = (Long) eval(args.get(0).expr(), slots);
                yield switch (c.builtin) {
                    case IS_DIGIT -> Stdlib.isDigit(ch);
                    case IS_ALPHA -> Stdlib.isAlpha(ch);
                    case IS_ALNUM -> Stdlib.isAlpha(ch) || Stdlib.isDigit(ch);
                    case IS_SPACE -> Stdlib.isSpace(ch);
                    case IS_UPPER -> Stdlib.isUpper(ch);
                    case IS_HEX_DIGIT -> Stdlib.isDigit(ch) || ch >= 'a' && ch <= 'f' || ch >= 'A' && ch <= 'F';
                    case IS_PUNCT -> ch > ' ' && ch < 127 && !Stdlib.isAlpha(ch) && !Stdlib.isDigit(ch);
                    default -> Stdlib.isLower(ch);
                };
            }
            case TO_UPPER, TO_LOWER -> {
                Object v = eval(args.get(0).expr(), slots);
                boolean upper = c.builtin == Builtin.TO_UPPER;
                if (v instanceof StrV s) yield Stdlib.mapCase(s, upper, meter);
                yield upper ? Stdlib.toUpper((Long) v) : Stdlib.toLower((Long) v);
            }
            case LAST_INDEX_OF -> {
                Object xs = eval(args.get(0).expr(), slots);
                Object x = eval(args.get(1).expr(), slots);
                yield xs instanceof StrV s ? (long) Stdlib.findLast(s.b, s.len, Stdlib.pattern(x, meter), meter)
                    : Stdlib.lastIndexOf(xs, x, Type.elementOf(args.get(0).expr().type), meter);
            }
            case CONTAINS, INDEX_OF -> {
                Object xs = eval(args.get(0).expr(), slots);
                Object x = eval(args.get(1).expr(), slots);
                Type ct = args.get(0).expr().type;
                if (ct instanceof Type.MapT mt) yield Stdlib.find(((MapV) xs).keys, ((MapV) xs).len, x, mt.key(), meter) >= 0;
                if (ct instanceof Type.SetT st) yield Stdlib.find(((ListV) xs).items, ((ListV) xs).len, x, st.elem(), meter) >= 0;
                if (xs instanceof DequeV d) {
                    for (int i = 0; i < d.len; i++) {
                        meter.elements(1);
                        if (Values.equal(d.get(i), x, ((Type.DequeT) ct).elem(), meter)) yield true;
                    }
                    yield false;
                }
                int from = 0;
                if (args.size() == 3) {
                    long f = (Long) eval(args.get(2).expr(), slots);
                    PrimKind fk = Type.kind(args.get(2).expr().type);
                    int n = length(xs);
                    if (!Stdlib.within(f, n) || fk == PrimKind.U64 && f < 0) {
                        throw new Trap(Code.R0003, c.span, "index_of start " + IntOps.toString(fk, f) + " is out of range for length " + n);
                    }
                    from = (int) f;
                }
                long at = xs instanceof StrV s ? Stdlib.find(s.b, s.len, Stdlib.pattern(x, meter), from, meter)
                    : Stdlib.indexOf(xs, x, Type.elementOf(args.get(0).expr().type), from, meter);
                yield c.builtin == Builtin.CONTAINS ? (Object) (at >= 0) : (Object) at;
            }
            case COUNT -> {
                Object xs = eval(args.get(0).expr(), slots);
                Object x = eval(args.get(1).expr(), slots);
                yield xs instanceof StrV s ? Stdlib.count(s, Stdlib.pattern(x, meter), c.span, meter)
                    : Stdlib.count(xs, x, Type.elementOf(args.get(0).expr().type), meter);
            }
            case STARTS_WITH, ENDS_WITH -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                byte[] p = Stdlib.pattern(eval(args.get(1).expr(), slots), meter);
                yield c.builtin == Builtin.STARTS_WITH ? Stdlib.startsWith(s, p, meter) : Stdlib.endsWith(s, p, meter);
            }
            case SLICE -> {
                Object xs = eval(args.get(0).expr(), slots);
                long from = (Long) eval(args.get(1).expr(), slots);
                long to = (Long) eval(args.get(2).expr(), slots);
                yield Stdlib.slice(xs, c.type, from, Type.kind(args.get(1).expr().type), to,
                    Type.kind(args.get(2).expr().type), c.span, meter);
            }
            case TRIM, TRIM_START, TRIM_END -> {
                yield Stdlib.trim((StrV) eval(args.get(0).expr(), slots), c.builtin != Builtin.TRIM_END,
                    c.builtin != Builtin.TRIM_START, meter);
            }
            case IS_UTF8 -> Stdlib.isUtf8((StrV) eval(args.get(0).expr(), slots), meter);
            case CHAR_COUNT -> Stdlib.charCount((StrV) eval(args.get(0).expr(), slots), meter);
            case CHARS -> Stdlib.chars((StrV) eval(args.get(0).expr(), slots), (Type.ListT) c.type, c.span, meter);
            case PUSH_CHAR -> {
                Ref target = ref(args.get(0).expr(), slots);
                long cp = (Long) eval(args.get(1).expr(), slots);
                Stdlib.pushChar((StrV) target.get(), cp, Type.kind(args.get(1).expr().type), c.span);
                yield null;
            }
            case SLICE_CHARS -> {
                StrV xs = (StrV) eval(args.get(0).expr(), slots);
                long from = (Long) eval(args.get(1).expr(), slots);
                long to = (Long) eval(args.get(2).expr(), slots);
                yield Stdlib.sliceChars(xs, from, Type.kind(args.get(1).expr().type), to, Type.kind(args.get(2).expr().type),
                    c.span, meter);
            }
            case SPLIT_CSV -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                byte sep = args.size() > 1 ? (byte) (long) (Long) eval(args.get(1).expr(), slots) : (byte) ',';
                Type.ListT lt = (Type.ListT) c.type;
                meter.slots(lt.cap());
                ListV r = new ListV(new Object[lt.cap()], 0);
                Stdlib.csv("split_csv", r, s, sep, lt, false, c.span, meter);
                yield r;
            }
            case TRY_SPLIT_CSV -> {
                ListV parts = (ListV) ref(args.get(0).expr(), slots).get();
                StrV s = (StrV) eval(args.get(1).expr(), slots);
                byte sep = args.size() > 2 ? (byte) (long) (Long) eval(args.get(2).expr(), slots) : (byte) ',';
                yield Stdlib.csv("split_csv", parts, s, sep, (Type.ListT) args.get(0).expr().type, true, c.span, meter);
            }
            case TRY_SPLIT, TRY_WORDS -> {
                ListV parts = (ListV) ref(args.get(0).expr(), slots).get();
                StrV s = (StrV) eval(args.get(1).expr(), slots);
                byte[] sep = c.builtin == Builtin.TRY_SPLIT ? Stdlib.pattern(eval(args.get(2).expr(), slots), meter) : null;
                yield Stdlib.trySplit(parts, s, sep, (Type.ListT) args.get(0).expr().type, c.span, meter);
            }
            case FIXED -> {
                double x = (Double) eval(args.get(0).expr(), slots);
                long d = (Long) eval(args.get(1).expr(), slots);
                PrimKind k = Type.kind(args.get(1).expr().type);
                if (!inRange(k, d, Format.MAX_DECIMALS)) {
                    throw new Trap(Code.R0013, c.span, "fixed() needs 0 to " + Format.MAX_DECIMALS + " decimals, found "
                        + IntOps.toString(k, d));
                }
                meter.units(Meter.floatText(x));
                yield text(c, Format.formatFixed(x, (int) d).getBytes(StandardCharsets.US_ASCII));
            }
            case TO_BASE -> {
                long n = (Long) eval(args.get(0).expr(), slots);
                long base = (Long) eval(args.get(1).expr(), slots);
                int radix = radix(c, args.get(1).expr().type, base);
                String t = IntOps.toBig(Type.kind(args.get(0).expr().type), n).toString(radix);
                yield text(c, t.getBytes(StandardCharsets.US_ASCII));
            }
            case PAD_LEFT, PAD_RIGHT, PAD_CENTER -> {
                Expr value = args.get(0).expr();
                ByteArrayOutputStream text = new ByteArrayOutputStream();
                Format.format(ByteSink.of(text), eval(value, slots), value.type, false, meter);
                long width = (Long) eval(args.get(1).expr(), slots);
                byte fill = (byte) (long) (Long) eval(args.get(2).expr(), slots);
                PrimKind k = Type.kind(args.get(1).expr().type);
                if (!(k.signed && width < 0) && !inRange(k, width, Format.MAX_PAD)) {
                    throw new Trap(Code.R0013, c.span, c.name + "() width must be at most " + Format.MAX_PAD + ", found "
                        + IntOps.toString(k, width));
                }
                byte[] t = text.toByteArray();
                int pad = (int) Math.max(0, width - t.length);
                byte[] out = new byte[t.length + pad];
                int at = c.builtin == Builtin.PAD_LEFT ? pad : c.builtin == Builtin.PAD_CENTER ? pad / 2 : 0;
                System.arraycopy(t, 0, out, at, t.length);
                Arrays.fill(out, 0, at, fill);
                Arrays.fill(out, at + t.length, out.length, fill);
                if (pad > 0 && at > 0 && c.builtin == Builtin.PAD_LEFT && fill == '0' && t[0] == '-' && Builtin.zeroPadsAfterSign(value)) {
                    out[0] = '-';
                    out[pad] = '0';
                }
                yield text(c, out);
            }
            case IS_FLOAT -> Stdlib.isFloat((StrV) eval(args.get(0).expr(), slots), meter);
            case IS_INT -> Stdlib.isInt((StrV) eval(args.get(0).expr(), slots), meter);
            case SPLIT, WORDS -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                byte[] sep = c.builtin == Builtin.SPLIT ? Stdlib.pattern(eval(args.get(1).expr(), slots), meter) : null;
                yield Stdlib.split(c.name, s, sep, (Type.ListT) c.type, c.span, meter);
            }
            case JOIN -> {
                Object parts = eval(args.get(0).expr(), slots);
                byte[] sep = Stdlib.pattern(eval(args.get(1).expr(), slots), meter);
                yield Stdlib.join(parts, sep, (Type.Str) c.type, c.span, meter);
            }
            case REPLACE -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                byte[] from = Stdlib.pattern(eval(args.get(1).expr(), slots), meter);
                byte[] to = Stdlib.pattern(eval(args.get(2).expr(), slots), meter);
                yield Stdlib.replace(s, from, to, (Type.Str) c.type, c.span, meter);
            }
            case SORT, REVERSE -> {
                Object xs = ref(args.get(0).expr(), slots).get();
                if (c.builtin == Builtin.SORT) Stdlib.sort(xs, args.get(0).expr().type, meter);
                else Stdlib.reverse(xs, meter);
                yield null;
            }
            case DEDUP -> {
                Stdlib.dedup(ref(args.get(0).expr(), slots).get(), args.get(0).expr().type, meter);
                yield null;
            }
            case BINARY_SEARCH, LOWER_BOUND, UPPER_BOUND -> {
                Object xs = eval(args.get(0).expr(), slots);
                Type elem = Type.elementOf(args.get(0).expr().type);
                Object x = eval(args.get(1).expr(), slots);
                // A str is compared as it is, whatever its capacity: copying it to the element's could cut it short.
                if (!(elem instanceof Type.Str)) x = Values.coerce(x, elem, meter);
                if (c.builtin == Builtin.BINARY_SEARCH) yield Stdlib.binarySearch(items(xs), length(xs), x, elem, meter);
                yield (long) Stdlib.bound(items(xs), length(xs), x, elem, c.builtin == Builtin.UPPER_BOUND, meter);
            }
            case INSERT -> {
                if (args.get(0).expr().type instanceof Type.MapT mt) {
                    MapV m = (MapV) ref(args.get(0).expr(), slots).get();
                    Object k = Values.coerce(owned(args.get(1).expr(), slots), mt.key(), meter);
                    Object v = Values.coerce(owned(args.get(2).expr(), slots), mt.value(), meter);
                    Stdlib.mapPut(m, k, v, mt.key(), c.span, meter);
                    yield null;
                }
                if (args.get(0).expr().type instanceof Type.SetT st) {
                    ListV s = (ListV) ref(args.get(0).expr(), slots).get();
                    Stdlib.setInsert(s, Values.coerce(owned(args.get(1).expr(), slots), st.elem(), meter), st.elem(), c.span, meter);
                    yield null;
                }
                Object xs = ref(args.get(0).expr(), slots).get();
                long i = (Long) eval(args.get(1).expr(), slots);
                Type elem = Type.elementOf(args.get(0).expr().type);
                Object v = Values.coerce(owned(args.get(2).expr(), slots), elem, meter);
                Stdlib.insert(xs, i, Type.kind(args.get(1).expr().type), v, c.span, meter);
                yield null;
            }
            case REMOVE -> {
                if (args.get(0).expr().type instanceof Type.MapT mt) {
                    MapV m = (MapV) ref(args.get(0).expr(), slots).get();
                    yield Stdlib.mapRemove(m, eval(args.get(1).expr(), slots), mt.key(), meter);
                }
                if (args.get(0).expr().type instanceof Type.SetT st) {
                    ListV s = (ListV) ref(args.get(0).expr(), slots).get();
                    yield Stdlib.setRemove(s, eval(args.get(1).expr(), slots), st.elem(), meter);
                }
                Object xs = ref(args.get(0).expr(), slots).get();
                yield Stdlib.remove(xs, num(c, 1, slots), Type.kind(args.get(1).expr().type), c.span, meter);
            }
            case COMPARE -> (long) Integer.signum(Stdlib.compare(arg(c, 0, slots), arg(c, 1, slots), args.get(0).expr().type, meter));
            case KEYS, VALUES -> {
                Type.MapT mt = (Type.MapT) args.get(0).expr().type;
                MapV m = (MapV) eval(args.get(0).expr(), slots);
                Object[] from = c.builtin == Builtin.KEYS ? m.keys : m.vals;
                meter.slots(mt.cap());
                meter.elements(m.len);
                Object[] out = new Object[mt.cap()];
                for (int i = 0; i < m.len; i++) out[i] = Values.copy(from[i], meter);
                yield new ListV(out, m.len);
            }
            case DAYS_FROM_DATE -> {
                long y = (Long) eval(args.get(0).expr(), slots);
                long m = (Long) eval(args.get(1).expr(), slots);
                long d = (Long) eval(args.get(2).expr(), slots);
                if (!Stdlib.dateExists(y, m, d)) {
                    throw new Trap(Code.R0013, c.span, "days_from_date() needs a date that exists, in the years 1 to 9999, "
                        + "found year " + y + ", month " + m + ", day " + d);
                }
                yield Stdlib.daysFromDate(y, m, d);
            }
            case DATE_FROM_DAYS -> {
                long z = days(c, (Long) eval(args.get(0).expr(), slots));
                meter.elements(1);
                long[] ymd = Stdlib.dateFromDays(z);
                yield new StructV(new Object[] {ymd[0], ymd[1], ymd[2]});
            }
            case WEEKDAY -> (Math.floorMod(num(c, 0, slots), 7L) + 3) % 7 + 1;
            case PARSE_DATE -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                meter.bytes(Math.min(s.len, 10));
                long d = Stdlib.parseDate(s);
                yield option(d == Long.MIN_VALUE ? null : d);
            }
            case HASH -> {
                Object v = eval(args.get(0).expr(), slots);
                long h = 0xcbf29ce484222325L;
                if (v instanceof StrV s) {
                    meter.bytesOneByOne(s.len);
                    for (int i = 0; i < s.len; i++) h = (h ^ (s.b[i] & 0xff)) * 0x100000001b3L;
                } else {
                    Object[] items = items(v);
                    int n = length(v);
                    meter.bytesOneByOne(n);
                    for (int i = 0; i < n; i++) h = (h ^ ((Long) items[i] & 0xff)) * 0x100000001b3L;
                }
                yield h;
            }
            case VARIANTS -> {
                Object[] vals = new Object[args.size()];
                for (int i = 0; i < vals.length; i++) vals[i] = eval(args.get(i).expr(), slots);
                meter.slots(vals.length);
                yield new ArrV(vals);
            }
            default -> runBuiltin3(c, slots);
        };
    }

    private Object runBuiltin3(Call c, Object[] slots) {
        List<Arg> args = c.args;
        return switch (c.builtin) {
            case GET_OR -> {
                Type.MapT mt = (Type.MapT) args.get(0).expr().type;
                MapV m = (MapV) eval(args.get(0).expr(), slots);
                Object k = eval(args.get(1).expr(), slots);
                Object d = eval(args.get(2).expr(), slots);
                int i = Stdlib.find(m.keys, m.len, k, mt.key(), meter);
                // The value found is the map's own, and a default in a variable or constant is that one's: the result is
                // a copy of either, as the C backend makes, so that storing it and changing it changes neither.
                Object v = i >= 0 ? m.vals[i] : d;
                if (i >= 0 || stored(args.get(2).expr())) v = Values.copy(v, meter);
                yield Values.coerce(v, mt.value(), meter);
            }
            case UNWRAP_OR -> {
                Expr o = args.get(0).expr();
                EnumV e = (EnumV) eval(o, slots);
                Expr d = args.get(1).expr();
                Object dv = eval(d, slots);
                boolean ok = succeeded(o.type, e);
                // As get_or: the value is the variable's or the default's own, so the result is a copy of either.
                Object v = ok ? e.payload[0] : dv;
                if (stored(ok ? o : d)) v = Values.copy(v, meter);
                yield Values.coerce(v, c.type, meter);
            }
            case IS_SOME, IS_NONE, IS_OK, IS_ERR -> {
                Expr o = args.get(0).expr();
                boolean ok = succeeded(o.type, (EnumV) eval(o, slots));
                yield c.builtin == Builtin.IS_SOME || c.builtin == Builtin.IS_OK ? ok : !ok;
            }
            case STRIP_PREFIX, STRIP_SUFFIX -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                byte[] p = Stdlib.pattern(eval(args.get(1).expr(), slots), meter);
                boolean prefix = c.builtin == Builtin.STRIP_PREFIX;
                boolean has = prefix ? Stdlib.startsWith(s, p, meter) : Stdlib.endsWith(s, p, meter);
                int from = has && prefix ? p.length : 0;
                int to = has && !prefix ? s.len - p.length : s.len;
                meter.bytes(s.b.length);
                byte[] b = new byte[s.b.length];
                System.arraycopy(s.b, from, b, 0, to - from);
                yield new StrV(b, to - from);
            }
            case TO_JSON -> {
                Expr e = args.get(0).expr();
                ByteArrayOutputStream out = new Bytes();
                JsonText.write(out, eval(e, slots), e.type, c.span, meter);
                yield text(c, out.toByteArray());
            }
            case VARIANT_NAME -> {
                Expr e = args.get(0).expr();
                EnumV ev = (EnumV) eval(e, slots);
                yield text(c, ((Type.EnumT) e.type).decl().variants.get(ev.tag).name.getBytes(StandardCharsets.UTF_8));
            }
            case PARSE_VARIANT -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                meter.bytes(s.len);
                List<Variant> vs = ((Type.EnumT) ((Type.EnumT) c.type).decl().variants.get(1).payload.get(0)).decl().variants;
                for (Variant v : vs) {
                    byte[] name = v.name.getBytes(StandardCharsets.UTF_8);
                    if (Arrays.equals(s.b, 0, s.len, name, 0, name.length)) yield option(new EnumV(v.index, new Object[0]));
                }
                yield option(null);
            }
            case FROM_JSON -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                meter.bytes(s.len);
                Object v = JsonValues.decodeText(s.b, s.len, ((Type.EnumT) c.type).decl().variants.get(1).payload.get(0), meter);
                if (v == null) yield option(null);
                meter.elements(1);
                yield option(v);
            }
            case RE_REPLACE, RE_SPLIT -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                Regex.Program prog = regex(c, (StrV) eval(args.get(1).expr(), slots));
                byte[] to = c.builtin == Builtin.RE_REPLACE ? Stdlib.pattern(eval(args.get(2).expr(), slots), meter) : null;
                int cap = c.type instanceof Type.Str st ? st.cap() : 0;
                byte[] out = to != null ? new byte[cap] : null;
                long need = 0;
                Type.ListT lt = c.type instanceof Type.ListT l ? l : null;
                ListV parts = null;
                if (lt != null) {
                    meter.slots(lt.cap());
                    parts = new ListV(new Object[lt.cap()], 0);
                }
                int pos = 0;
                int noEmpty = -1;
                while (true) {
                    long m = Regex.run(prog, s.b, s.len, false, pos, noEmpty, meter);
                    int from = m < 0 ? s.len : (int) (m >>> 32);
                    int end = m < 0 ? s.len : (int) (m & 0xFFFFFFFFL);
                    if (parts != null) {
                        Stdlib.piece("re_split", parts, s, pos, from, ((Type.Str) lt.elem()).cap(), lt, false, c.span, meter);
                    } else {
                        need = put(out, need, s.b, pos, from - pos);
                        if (m >= 0) need = put(out, need, to, 0, to.length);
                    }
                    if (m < 0) break;
                    noEmpty = from == end ? end : -1;
                    pos = end;
                }
                if (parts != null) yield parts;
                if (need > cap) {
                    throw new Trap(Code.R0004, c.span, "re_replace needs " + need + " bytes, more than str capacity " + cap,
                        TrapHints.resultText("re_replace"));
                }
                meter.bytes(cap + need);
                yield new StrV(out, (int) need);
            }
            case RE_MATCH, RE_FIND -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                Regex.Program prog = regex(c, (StrV) eval(args.get(1).expr(), slots));
                long r = Regex.run(prog, s.b, s.len, c.builtin == Builtin.RE_MATCH, meter);
                if (c.builtin == Builtin.RE_MATCH) yield r >= 0;
                if (r < 0) yield option(null);
                meter.elements(1);
                yield option(new StructV(new Object[] {r >>> 32, r & 0xFFFFFFFFL}));
            }
            case SPLIT_ONCE -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                byte[] sep = Stdlib.pattern(eval(args.get(1).expr(), slots), meter);
                if (sep.length == 0) throw new Trap(Code.R0013, c.span, "split_once separator is empty");
                int at = Stdlib.find(s.b, s.len, sep, 0, meter);
                if (at < 0) yield option(null);
                // Each piece has the capacity of its element of the result, at least that of s.
                List<Type> caps = ((Type.TupleT) ((Type.EnumT) c.type).decl().variants.get(1).payload.get(0)).elems();
                int cap0 = ((Type.Str) caps.get(0)).cap();
                int cap1 = ((Type.Str) caps.get(1)).cap();
                meter.bytes((long) cap0 + cap1);
                byte[] before = new byte[cap0];
                System.arraycopy(s.b, 0, before, 0, at);
                byte[] after = new byte[cap1];
                int rest = s.len - at - sep.length;
                System.arraycopy(s.b, at + sep.length, after, 0, rest);
                meter.elements(1);
                yield option(new StructV(new Object[] {new StrV(before, at), new StrV(after, rest)}));
            }
            case REPEAT -> {
                byte[] p = Stdlib.pattern(eval(args.get(0).expr(), slots), meter);
                long n = (Long) eval(args.get(1).expr(), slots);
                PrimKind k = Type.kind(args.get(1).expr().type);
                if (!inRange(k, n, Format.MAX_PAD)) {
                    throw new Trap(Code.R0013, c.span, "repeat() needs a count of 0 to " + Format.MAX_PAD + ", found "
                        + IntOps.toString(k, n));
                }
                long total = p.length * n;
                if (total > Format.MAX_PAD) {
                    throw new Trap(Code.R0013, c.span, "repeat() would make " + total + " bytes, more than " + Format.MAX_PAD);
                }
                byte[] out = new byte[(int) total];
                // Doubling what is written so far: a few bulk copies, however many short pieces there are.
                if (total > 0) {
                    System.arraycopy(p, 0, out, 0, p.length);
                    for (int done = p.length; done < total; done *= 2) {
                        System.arraycopy(out, 0, out, done, (int) Math.min(done, total - done));
                    }
                }
                yield text(c, out);
            }
            case MIN_BY, MAX_BY -> {
                Expr xs = args.get(0).expr();
                Object v = eval(xs, slots);
                Object[] items = items(v);
                int n = nonEmpty(c, v);
                boolean min = c.builtin == Builtin.MIN_BY;
                Object best = items[0];
                for (int i = 1; i < n; i++) {
                    meter.elements(1);
                    // The first of the smallest: x replaces it only when x comes before it; of the largest, when it comes
                    // before x.
                    if (min ? test(c, items[i], best) : test(c, best, items[i])) best = items[i];
                }
                yield stored(xs) ? Values.copy(best, meter) : best;
            }
            case POP_FRONT -> {
                Object xs = ref(args.get(0).expr(), slots).get();
                int n = length(xs);
                if (n == 0) {
                    throw new Trap(Code.R0012, c.span, "pop_front from an empty "
                            + (xs instanceof StrV ? "str" : xs instanceof DequeV ? "deque" : "list"),
                        TrapHints.emptyPop("pop_front", text(args.get(0).expr().span)));
                }
                if (xs instanceof DequeV d) {
                    Object v = d.items[d.head];
                    d.items[d.head] = null;
                    d.head = d.slot(1);
                    d.len--;
                    yield v;
                }
                yield Stdlib.remove(xs, 0, PrimKind.I64, c.span, meter);
            }
            case SWAP -> {
                if (args.size() == 2) {
                    Ref a = ref(args.get(0).expr(), slots);
                    Ref b = ref(args.get(1).expr(), slots);
                    Object x = a.get();
                    a.set(b.get());
                    b.set(x);
                    yield null;
                }
                Object xs = ref(args.get(0).expr(), slots).get();
                long i = (Long) eval(args.get(1).expr(), slots);
                long j = (Long) eval(args.get(2).expr(), slots);
                Stdlib.swap(xs, i, Type.kind(args.get(1).expr().type), j, Type.kind(args.get(2).expr().type), c.span, meter);
                yield null;
            }
            case UNION, INTERSECTION, DIFFERENCE, SYMMETRIC_DIFFERENCE -> {
                Type.SetT st = (Type.SetT) c.type;
                ListV a = (ListV) eval(args.get(0).expr(), slots);
                ListV b = (ListV) eval(args.get(1).expr(), slots);
                yield Stdlib.setOp(c.builtin, a, b, st, c.span, meter);
            }
            case IS_SORTED -> {
                Object xs = eval(args.get(0).expr(), slots);
                if (xs instanceof StrV str) {
                    meter.bytes(str.len);
                    for (int i = 1; i < str.len; i++) if ((str.b[i - 1] & 0xFF) > (str.b[i] & 0xFF)) yield false;
                    yield true;
                }
                Object[] items = items(xs);
                int n = length(xs);
                Type elem = Type.elementOf(args.get(0).expr().type);
                for (int i = 1; i < n; i++) {
                    meter.elements(1);
                    if (Stdlib.compare(items[i - 1], items[i], elem, meter) > 0) yield false;
                }
                yield true;
            }
            case EXTEND -> {
                ListV l = (ListV) ref(args.get(0).expr(), slots).get();
                Expr ys = args.get(1).expr();
                Object v = eval(ys, slots);
                Object[] items = items(v);
                int n = length(v);
                if (n > l.items.length - l.len) {
                    throw new Trap(Code.R0004, c.span, "extend exceeds list capacity " + l.items.length + " (length " + l.len
                        + ", adding " + n + ")", TrapHints.extendFull(text(args.get(0).expr().span)));
                }
                Type elem = Type.elementOf(args.get(0).expr().type);
                boolean copy = stored(ys);
                for (int i = 0; i < n; i++) {
                    meter.elements(1);
                    Object x = copy ? Values.copy(items[i], meter) : items[i];
                    l.items[l.len++] = Values.coerce(x, elem, meter);
                }
                yield null;
            }
            case FILL -> {
                Object xs = ref(args.get(0).expr(), slots).get();
                Type elem = Type.elementOf(args.get(0).expr().type);
                Object v = Values.coerce(owned(args.get(1).expr(), slots), elem, meter);
                if (xs instanceof StrV str) {
                    meter.bytes(str.len);
                    Arrays.fill(str.b, 0, str.len, (byte) (long) (Long) v);
                    yield null;
                }
                Object[] items = items(xs);
                int n = length(xs);
                for (int i = 0; i < n; i++) {
                    meter.elements(1);
                    items[i] = i == 0 ? v : Values.copy(v, meter);
                }
                yield null;
            }
            case ROTATE -> {
                Object xs = ref(args.get(0).expr(), slots).get();
                long k = (Long) eval(args.get(1).expr(), slots);
                PrimKind kk = Type.kind(args.get(1).expr().type);
                int n = length(xs);
                if (n == 0) yield null;
                int r = (int) (kk.signed ? Math.floorMod(k, (long) n) : Long.remainderUnsigned(k, n));
                if (r == 0) yield null;
                if (xs instanceof StrV str) {
                    meter.bytes(n);
                    byte[] head = Arrays.copyOfRange(str.b, 0, r);
                    System.arraycopy(str.b, r, str.b, 0, n - r);
                    System.arraycopy(head, 0, str.b, n - r, r);
                    yield null;
                }
                Object[] items = items(xs);
                meter.elements(n);
                Object[] head = Arrays.copyOfRange(items, 0, r);
                System.arraycopy(items, r, items, 0, n - r);
                System.arraycopy(head, 0, items, n - r, r);
                yield null;
            }
            case GET -> {
                Type.MapT mt = (Type.MapT) args.get(0).expr().type;
                MapV m = (MapV) eval(args.get(0).expr(), slots);
                Object k = eval(args.get(1).expr(), slots);
                int i = Stdlib.find(m.keys, m.len, k, mt.key(), meter);
                yield option(i >= 0 ? Values.copy(m.vals[i], meter) : null);
            }
            case FIRST_KEY, LAST_KEY, FLOOR_KEY, CEIL_KEY -> {
                Object v = eval(args.get(0).expr(), slots);
                Object[] keys = v instanceof MapV m ? m.keys : ((ListV) v).items;
                int n = v instanceof MapV m ? m.len : ((ListV) v).len;
                Type t = args.get(0).expr().type;
                Type kt = t instanceof Type.MapT mt ? mt.key() : ((Type.SetT) t).elem();
                int at = switch (c.builtin) {
                    case FIRST_KEY -> n > 0 ? 0 : -1;
                    case LAST_KEY -> n - 1;
                    default -> {
                        Object k = eval(args.get(1).expr(), slots);
                        int i = Stdlib.find(keys, n, k, kt, meter);
                        if (i >= 0) yield i;
                        // Not there: -i - 1 is where it would go, after the keys before it and before those after it.
                        int pos = -i - 1;
                        yield c.builtin == Builtin.FLOOR_KEY ? pos - 1 : pos < n ? pos : -1;
                    }
                };
                yield option(at >= 0 ? Values.copy(keys[at], meter) : null);
            }
            case COMPLEMENT -> {
                Type.SetT st = (Type.SetT) c.type;
                ListV a = (ListV) eval(args.get(0).expr(), slots);
                int n = ((Type.EnumT) st.elem()).decl().variants.size();
                meter.slots(n);
                Object[] out = new Object[st.cap()];
                int k = 0;
                int i = 0;
                for (int tag = 0; tag < n; tag++) {
                    if (i < a.len && ((EnumV) a.items[i]).tag == tag) {
                        i++;
                        continue;
                    }
                    if (k == out.length) throw new Trap(Code.R0004, c.span, "complement exceeds set capacity " + st.cap());
                    out[k++] = new EnumV(tag, new Object[0]);
                }
                yield new ListV(out, k);
            }
            case TO_BITS -> {
                ListV a = (ListV) eval(args.get(0).expr(), slots);
                meter.elements(a.len);
                long bits = 0;
                for (int i = 0; i < a.len; i++) bits |= 1L << ((EnumV) a.items[i]).tag;
                yield bits;
            }
            case FROM_BITS -> {
                long bits = (Long) eval(args.get(0).expr(), slots);
                Type.SetT st = (Type.SetT) ((Type.EnumT) c.type).decl().variants.get(1).payload.get(0);
                int n = ((Type.EnumT) st.elem()).decl().variants.size();
                if (n < 64 && bits >>> n != 0 || Long.bitCount(bits) > st.cap()) yield option(null);
                meter.slots(st.cap());
                Object[] out = new Object[st.cap()];
                int k = 0;
                for (int tag = 0; tag < n; tag++) if ((bits >>> tag & 1) != 0) out[k++] = new EnumV(tag, new Object[0]);
                yield option(new ListV(out, k));
            }
            case IS_SUBSET -> {
                Type.SetT st = (Type.SetT) args.get(0).expr().type;
                ListV a = (ListV) eval(args.get(0).expr(), slots);
                ListV b = (ListV) eval(args.get(1).expr(), slots);
                int j = 0;
                for (int i = 0; i < a.len; i++) {
                    int cmp = 1;
                    while (j < b.len) {
                        meter.elements(1);
                        cmp = Stdlib.compare(b.items[j], a.items[i], st.elem(), meter);
                        if (cmp >= 0) break;
                        j++;
                    }
                    if (cmp != 0) yield false;
                    j++;
                }
                yield true;
            }
            case FOLD -> {
                Object xs = eval(args.get(0).expr(), slots);
                Object acc = Values.coerce(owned(args.get(1).expr(), slots), c.type, meter);
                Object[] items = items(xs);
                int n = length(xs);
                for (int i = 0; i < n; i++) {
                    meter.elements(1);
                    acc = apply(c, acc, items[i]);
                }
                yield acc;
            }
            case TRANSFORM -> {
                Object xs = eval(args.get(0).expr(), slots);
                Object[] items = items(xs);
                int n = length(xs);
                meter.slots(items.length);
                Object[] out = new Object[items.length];
                for (int i = 0; i < n; i++) {
                    meter.elements(1);
                    out[i] = apply(c, items[i]);
                }
                yield xs instanceof ListV ? new ListV(out, n) : new ArrV(out);
            }
            case ZIP -> {
                Object a = eval(args.get(0).expr(), slots);
                Object b = eval(args.get(1).expr(), slots);
                Object[] xa = items(a);
                Object[] xb = items(b);
                int n = Math.min(length(a), length(b));
                int cap = ((Type.ListT) c.type).cap();
                meter.slots(cap);
                Object[] out = new Object[cap];
                for (int i = 0; i < n; i++) {
                    meter.elements(1);
                    out[i] = new StructV(new Object[] {Values.copy(xa[i], meter), Values.copy(xb[i], meter)});
                }
                yield new ListV(out, n);
            }
            case ABS_DIFF -> {
                Object a = eval(args.get(0).expr(), slots);
                Object b = eval(args.get(1).expr(), slots);
                if (Type.isFloat(c.type)) yield round(Math.abs((Double) a - (Double) b), c.type);
                PrimKind k = Type.kind(c.type);
                java.math.BigInteger d = IntOps.toBig(k, (Long) a).subtract(IntOps.toBig(k, (Long) b)).abs();
                if (k.signed && d.bitLength() > k.bits - 1) throw IntOps.overflow(c.span, k, "abs_diff");
                yield d.longValue();
            }
            case SIGN -> {
                Object v = eval(args.get(0).expr(), slots);
                if (Type.isFloat(c.type)) {
                    double d = (Double) v;
                    yield d > 0 ? 1.0 : d < 0 ? -1.0 : d;
                }
                long x = (Long) v;
                yield x == 0 ? 0L : Type.kind(c.type).signed && x < 0 ? -1L : 1L;
            }
            case POW_MOD -> Stdlib.powMod(Type.kind(c.type), num(c, 0, slots), num(c, 1, slots), num(c, 2, slots), c.span, meter);
            default -> runBuiltin4(c, slots);
        };
    }

    private Object runBuiltin4(Call c, Object[] slots) {
        List<Arg> args = c.args;
        return switch (c.builtin) {
            case MEAN, MEDIAN, VARIANCE, STDDEV -> {
                Object xs = eval(args.get(0).expr(), slots);
                Object[] items = items(xs);
                int n = nonEmpty(c, xs);
                PrimKind k = Type.kind(Type.elementOf(args.get(0).expr().type));
                double[] d = new double[n];
                for (int i = 0; i < n; i++) d[i] = Stdlib.toF64(k, items[i]);
                meter.elements(n);
                if (c.builtin == Builtin.MEDIAN) {
                    meter.elements((long) n * (64 - Long.numberOfLeadingZeros(n)));
                    yield Stdlib.median(d);
                }
                double mean = Stdlib.mean(d);
                if (c.builtin == Builtin.MEAN) yield mean;
                meter.elements(n);
                double v = Stdlib.variance(d, mean);
                yield c.builtin == Builtin.VARIANCE ? v : Math.sqrt(v);
            }
            case RANDOM_U64, RANDOM_INT, RANDOM_F64 -> {
                Ref rng = ref(args.get(0).expr(), slots);
                long[] state = {(Long) rng.get()};
                Object r;
                if (c.builtin == Builtin.RANDOM_INT) {
                    long lo = (Long) eval(args.get(1).expr(), slots);
                    long hi = (Long) eval(args.get(2).expr(), slots);
                    if (lo > hi) throw new Trap(Code.R0013, c.span, "random_int() needs lo <= hi, found lo " + lo + " and hi " + hi);
                    r = Stdlib.randomInt(state, lo, hi);
                } else {
                    long x = Stdlib.nextRandom(state);
                    r = c.builtin == Builtin.RANDOM_U64 ? (Object) x : (Object) ((x >>> 11) * 0x1.0p-53);
                }
                rng.set(state[0]);
                yield r;
            }
            case SHUFFLE -> {
                Object xs = ref(args.get(0).expr(), slots).get();
                Ref rng = ref(args.get(1).expr(), slots);
                long[] state = {(Long) rng.get()};
                Stdlib.shuffle(xs, state, meter);
                rng.set(state[0]);
                yield null;
            }
            case GROUP_DIGITS -> {
                long n = (Long) eval(args.get(0).expr(), slots);
                byte[] sep = Stdlib.pattern(eval(args.get(1).expr(), slots), meter);
                yield text(c, Codecs.groupDigits(IntOps.toString(Type.kind(args.get(0).expr().type), n), sep));
            }
            case SEAL -> {
                Object v = owned(args.get(0).expr(), slots);
                yield new StructV(new Object[] {Values.coerce(v, ((Type.StructT) c.type).decl().fields.get(0).type, meter)});
            }
            case TRUST -> {
                Expr x = args.get(0).expr();
                Object v = eval(x, slots);
                yield stored(x) ? Values.copy(v, meter) : v;
            }
            case DECLASSIFY -> {
                Expr s = args.get(0).expr();
                Object v = ((StructV) eval(s, slots)).fields[0];
                yield stored(s) ? Values.copy(v, meter) : v;
            }
            case SECRET_EQ -> {
                StrV a = secretText(eval(args.get(0).expr(), slots));
                StrV b = secretText(eval(args.get(1).expr(), slots));
                // Charged by capacity, not length: the steps a call reports must not tell how long a secret is.
                meter.bytes(Math.max(a.b.length, b.b.length));
                yield Codecs.constantTimeEquals(Arrays.copyOf(a.b, a.len), Arrays.copyOf(b.b, b.len));
            }
            case HMAC_SHA256 -> {
                StrV key = secretText(eval(args.get(0).expr(), slots));
                byte[] in = Codecs.bytesOf(eval(args.get(1).expr(), slots));
                meter.bytes(key.b.length + in.length + 192);
                yield new StrV(Codecs.hmacSha256(Arrays.copyOf(key.b, key.len), in), 64);
            }
            case BASE64_ENCODE, HEX_ENCODE, URL_ENCODE, SHA256, CRC32 -> {
                Object v = eval(args.get(0).expr(), slots);
                byte[] in = Codecs.bytesOf(v);
                meter.bytes(in.length);
                yield switch (c.builtin) {
                    case BASE64_ENCODE -> text(c, Codecs.base64Encode(in));
                    case HEX_ENCODE -> text(c, Codecs.hexEncode(in));
                    case URL_ENCODE -> text(c, Codecs.urlEncode((StrV) v));
                    case SHA256 -> new StrV(Codecs.sha256(in), 64);
                    default -> Codecs.crc32(in);
                };
            }
            case BASE64_DECODE, HEX_DECODE, URL_DECODE -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                meter.bytesOneByOne(s.len);
                byte[] out = switch (c.builtin) {
                    case BASE64_DECODE -> Codecs.base64Decode(s);
                    case HEX_DECODE -> Codecs.hexDecode(s);
                    default -> Codecs.urlDecode(s);
                };
                if (out == null) yield option(null);
                int cap = ((Type.Str) ((Type.EnumT) c.type).decl().variants.get(1).payload.get(0)).cap();
                yield option(new StrV(Arrays.copyOf(out, cap), out.length));
            }
            case IS_LEAP_YEAR -> Codecs.isLeapYear((Long) eval(args.get(0).expr(), slots));
            case DAYS_IN_MONTH -> {
                long y = (Long) eval(args.get(0).expr(), slots);
                long m = (Long) eval(args.get(1).expr(), slots);
                if (m < 1 || m > 12) throw new Trap(Code.R0013, c.span, "days_in_month() needs a month from 1 to 12, found " + m);
                yield Codecs.daysInMonth(y, m);
            }
            case ADD_MONTHS -> {
                long z = (Long) eval(args.get(0).expr(), slots);
                long n = (Long) eval(args.get(1).expr(), slots);
                long r = Codecs.addMonths(days(c, z), n);
                if (r == Long.MIN_VALUE) throw new Trap(Code.R0013, c.span, "add_months() of " + n + " months leaves the years 1 to 9999");
                yield r;
            }
            case FORMAT_DATE -> {
                long z = days(c, (Long) eval(args.get(0).expr(), slots));
                meter.bytes(10);
                yield new StrV(Codecs.formatDate(z), 10);
            }
            case FORMAT_DATETIME -> {
                long t = (Long) eval(args.get(0).expr(), slots);
                if (t < Codecs.MIN_SECONDS || t > Codecs.MAX_SECONDS) {
                    throw new Trap(Code.R0013, c.span, "format_datetime() needs " + Codecs.MIN_SECONDS + " to " + Codecs.MAX_SECONDS
                        + " seconds, the years 1 to 9999, found " + t);
                }
                meter.bytes(20);
                yield new StrV(Codecs.formatDateTime(t), 20);
            }
            case PARSE_DATETIME -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                meter.bytes(Math.min(s.len, 64));
                long t = Codecs.parseDateTime(s);
                yield option(t == Long.MIN_VALUE ? null : t);
            }
            case NEXT_PERMUTATION -> {
                Object xs = ref(args.get(0).expr(), slots).get();
                yield Stdlib.nextPermutation(xs, args.get(0).expr().type, meter);
            }
            case NEXT_COMBINATION -> {
                Object idx = ref(args.get(0).expr(), slots).get();
                long n = (Long) eval(args.get(1).expr(), slots);
                Object[] items = items(idx);
                int k = length(idx);
                if (n < 0 || k > n) {
                    throw new Trap(Code.R0013, c.span, "next_combination() needs 0 <= len(idx) <= n, found " + k + " positions and n " + n);
                }
                meter.elements(k);
                for (int i = k - 1; i >= 0; i--) {
                    if ((Long) items[i] < n - k + i) {
                        items[i] = (Long) items[i] + 1;
                        for (int j = i + 1; j < k; j++) items[j] = (Long) items[j - 1] + 1;
                        yield true;
                    }
                }
                for (int j = 0; j < k; j++) items[j] = (long) j;
                yield false;
            }
            case UNIQUE -> {
                Stdlib.unique(ref(args.get(0).expr(), slots).get(), args.get(0).expr().type, meter);
                yield null;
            }
            case FREQUENCIES -> {
                Object xs = eval(args.get(0).expr(), slots);
                Type.MapT mt = (Type.MapT) c.type;
                yield Stdlib.frequencies(xs, mt, c.span, meter);
            }
            case FIRST, LAST -> {
                Object xs = eval(args.get(0).expr(), slots);
                int n = length(xs);
                if (n == 0) yield option(null);
                yield option(Values.copy(element(xs, c.builtin == Builtin.FIRST ? 0 : n - 1), meter));
            }
            case IS_ASCII -> {
                Object v = eval(args.get(0).expr(), slots);
                if (v instanceof StrV str) {
                    meter.bytes(str.len);
                    for (int i = 0; i < str.len; i++) if (str.b[i] < 0) yield false;
                    yield true;
                }
                yield (Long) v < 128;
            }
            case EQ_IGNORE_CASE -> {
                StrV a = (StrV) eval(args.get(0).expr(), slots);
                StrV b = (StrV) eval(args.get(1).expr(), slots);
                if (a.len != b.len) yield false;
                meter.bytesOneByOne(a.len);
                for (int i = 0; i < a.len; i++) if (Stdlib.toLower(a.b[i] & 0xFF) != Stdlib.toLower(b.b[i] & 0xFF)) yield false;
                yield true;
            }
            case CAPITALIZE -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                meter.bytesOneByOne(s.len);
                byte[] out = Arrays.copyOf(s.b, ((Type.Str) c.type).cap());
                for (int i = 0; i < s.len; i++) {
                    int ch = s.b[i] & 0xFF;
                    out[i] = (byte) (i == 0 ? Stdlib.toUpper(ch) : Stdlib.toLower(ch));
                }
                yield new StrV(out, s.len);
            }
            case ASSERT_EQ -> throw new IllegalStateException("assert_eq is an assert statement");
            case PANIC -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                ByteArrayOutputStream msg = new ByteArrayOutputStream();
                msg.writeBytes(utf8("panic: "));
                msg.write(s.b, 0, s.len);
                throw new Trap(Code.R0010, c.span, msg.toByteArray());
            }
            default -> runBuiltin5(c, slots);
        };
    }

    /** The builtins for money, the web, fitting text, statistics, dates and the rest of the math. */
    private Object runBuiltin5(Call c, Object[] slots) {
        List<Arg> args = c.args;
        switch (c.builtin) {
            case DIV_ROUND -> {
                return Money.divRound(Type.kind(c.type), num(c, 0, slots), num(c, 1, slots), c.span);
            }
            case ALLOCATE -> {
                long total = num(c, 0, slots);
                Object ws = eval(args.get(1).expr(), slots);
                Object[] items = items(ws);
                int n = length(ws);
                long[] w = new long[n];
                for (int i = 0; i < n; i++) w[i] = (Long) items[i];
                long[] parts = Money.allocate(total, w, c.span, meter);
                Object[] out = new Object[((Type.ListT) c.type).cap()];
                for (int i = 0; i < n; i++) out[i] = parts[i];
                meter.slots(out.length);
                return new ListV(out, n);
            }
            case PARSE_DECIMAL -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                int places = Money.places(c.name, Type.kind(args.get(1).expr().type), num(c, 1, slots), c.span);
                return option(Money.parseDecimal(s, places, meter));
            }
            case FORMAT_DECIMAL -> {
                PrimKind k = Type.kind(args.get(0).expr().type);
                long n = num(c, 0, slots);
                int places = Money.places(c.name, Type.kind(args.get(1).expr().type), num(c, 1, slots), c.span);
                return text(c, Money.formatDecimal(k, n, places));
            }
            case PERCENTILE, MODE -> {
                Object xs = eval(args.get(0).expr(), slots);
                Object[] items = items(xs);
                int n = length(xs);
                PrimKind k = Type.kind(Type.elementOf(args.get(0).expr().type));
                double p = c.builtin == Builtin.PERCENTILE ? (Double) eval(args.get(1).expr(), slots) : 0.0;
                nonEmpty(c, xs);
                meter.elements((long) n * (65 - Long.numberOfLeadingZeros(n)));
                if (c.builtin == Builtin.MODE) {
                    long[] v = new long[n];
                    for (int i = 0; i < n; i++) v[i] = (Long) items[i];
                    return Stdlib.mode(v, k == PrimKind.U64);
                }
                if (!(p >= 0.0 && p <= 100.0)) {
                    throw new Trap(Code.R0013, c.span, "percentile() needs a percentile from 0.0 to 100.0, found "
                        + Format.formatFloat(p));
                }
                double[] d = new double[n];
                for (int i = 0; i < n; i++) d[i] = Stdlib.toF64(k, items[i]);
                return Stdlib.percentile(d, p);
            }
            case HYPOT -> {
                double x = (Double) eval(args.get(0).expr(), slots);
                double y = (Double) eval(args.get(1).expr(), slots);
                meter.units(Meter.FLOAT_MATH);
                return round(FloatMath.hypot(x, y), c.type);
            }
            case CBRT, TANH -> {
                double x = (Double) eval(args.get(0).expr(), slots);
                meter.units(Meter.FLOAT_MATH);
                return round(c.builtin == Builtin.CBRT ? FloatMath.cbrt(x) : FloatMath.tanh(x), c.type);
            }
            case URL_SCHEME, URL_HOST, URL_PATH -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                return option(WebText.urlPart(s, c.builtin == Builtin.URL_SCHEME ? 0 : c.builtin == Builtin.URL_HOST ? 1 : 2, meter));
            }
            case URL_PORT -> {
                return option(WebText.urlPort((StrV) eval(args.get(0).expr(), slots), meter));
            }
            case QUERY_GET, JSON_GET -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                StrV key = (StrV) eval(args.get(1).expr(), slots);
                return option(c.builtin == Builtin.QUERY_GET ? WebText.queryGet(s, key, meter) : WebText.jsonGet(s, key, meter));
            }
            case HTML_ESCAPE, CSV_FIELD -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                meter.bytes(s.len);
                if (c.builtin == Builtin.HTML_ESCAPE) return text(c, WebText.htmlEscape(s));
                long sep = args.size() == 2 ? num(c, 1, slots) : ',';
                return text(c, WebText.csvField(s, (int) sep));
            }
            case BASE64URL_ENCODE -> {
                byte[] in = Codecs.bytesOf(eval(args.get(0).expr(), slots));
                meter.bytes(in.length);
                return text(c, WebText.base64UrlEncode(in));
            }
            case BASE64URL_DECODE -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                meter.bytesOneByOne(s.len);
                byte[] out = WebText.base64UrlDecode(s);
                if (out == null) return option(null);
                return option(new StrV(Arrays.copyOf(out, s.b.length), out.length));
            }
            case TRUNCATE -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                long max = num(c, 1, slots);
                PrimKind mk = Type.kind(args.get(1).expr().type);
                StrV suffix = args.size() == 3 ? (StrV) eval(args.get(2).expr(), slots) : new StrV(new byte[0], 0);
                if (mk == PrimKind.U64 && max < 0) max = Long.MAX_VALUE;
                if (max < suffix.len) {
                    throw new Trap(Code.R0013, c.span, "truncate() needs at least len(suffix), " + suffix.len + ", bytes, found "
                        + IntOps.toString(mk, max));
                }
                meter.bytes(s.b.length);
                int keep = WebText.truncateKeep(s, max, suffix.len);
                byte[] out = Arrays.copyOf(s.b, s.b.length);
                if (keep == s.len) return new StrV(out, s.len);
                Arrays.fill(out, keep, out.length, (byte) 0);
                System.arraycopy(suffix.b, 0, out, keep, suffix.len);
                return new StrV(out, keep + suffix.len);
            }
            case COLLAPSE_SPACE -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                meter.bytes(s.b.length);
                return WebText.collapseSpace(s);
            }
            case PARSE_TIME -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                meter.bytes(Math.min(s.len, 8));
                long t = Stdlib.parseTime(s);
                return option(t == Long.MIN_VALUE ? null : t);
            }
            case DAY_OF_YEAR -> {
                return Stdlib.dayOfYear(days(c, num(c, 0, slots)));
            }
            case ISO_WEEK -> {
                long[] yw = Stdlib.isoWeek(days(c, num(c, 0, slots)));
                meter.elements(1);
                return new StructV(new Object[] {yw[0], yw[1]});
            }
            default -> {
                return runBuiltin6(c, slots);
            }
        }
    }

    /** The payload type of the Option that a call returns. */
    private static Type optionPayload(Call c) {
        return ((Type.EnumT) c.type).decl().variants.get(1).payload.get(0);
    }

    /** The integer of kind k whose bytes are data[i..i+size], little-endian if le, as read_le and read_be read it. */
    private Object readBytes(Call c, boolean le, Object[] slots) {
        Object data = eval(c.args.get(0).expr(), slots);
        long i = num(c, 1, slots);
        PrimKind ik = Type.kind(c.args.get(1).expr().type);
        PrimKind k = Type.kind(c.type);
        int size = k.bits / 8;
        int len = length(data);
        // A u64 position past i64.MAX is negative here, and as far out of range.
        if (i < 0 || i > len - size) {
            throw new Trap(Code.R0003, c.span, c.name + "() reads " + size + " bytes from position " + IntOps.toString(ik, i)
                + ", but the data has " + len);
        }
        meter.bytes(size);
        long v = 0;
        for (int j = 0; j < size; j++) {
            long b = byteAt(data, (int) i + (le ? size - 1 - j : j));
            v = v << 8 | b;
        }
        return IntOps.truncate(k, v);
    }

    /** The byte at position i of a str, or of an array or list of u8. */
    private static long byteAt(Object data, int i) {
        if (data instanceof StrV s) return s.b[i] & 0xff;
        Object[] items = data instanceof ListV l ? l.items : ((ArrV) data).items;
        return (Long) items[i] & 0xff;
    }

    private Object runBuiltin6(Call c, Object[] slots) {
        List<Arg> args = c.args;
        switch (c.builtin) {
            case SHA1, SHA512 -> {
                byte[] in = Codecs.bytesOf(eval(args.get(0).expr(), slots));
                meter.bytes(in.length + 128);
                byte[] hex = Toolkit.hex(Toolkit.sha(c.builtin == Builtin.SHA1 ? "SHA-1" : "SHA-512", in));
                return new StrV(hex, hex.length);
            }
            case HMAC_SHA1, HMAC_SHA512 -> {
                StrV key = secretText(eval(args.get(0).expr(), slots));
                byte[] in = Codecs.bytesOf(eval(args.get(1).expr(), slots));
                meter.bytes(key.b.length + in.length + 384);
                byte[] hex = Toolkit.hex(Toolkit.hmac(c.builtin == Builtin.HMAC_SHA1 ? "SHA-1" : "SHA-512",
                    Arrays.copyOf(key.b, key.len), in));
                return new StrV(hex, hex.length);
            }
            case TOTP -> {
                StrV key = secretText(eval(args.get(0).expr(), slots));
                long t = num(c, 1, slots);
                // Charged by capacity, not length, as secret_eq is: the steps must not tell how long the key is.
                meter.bytes(key.b.length + 192);
                if (t < 0) throw new Trap(Code.R0013, c.span, "totp() needs a time of 0 or more, found " + t);
                byte[] code = Toolkit.totp(key.b, key.len, t);
                if (code == null) throw new Trap(Code.R0013, c.span, "totp() needs the key as Base32 text of at least one byte");
                return new StrV(code, 6);
            }
            case BASE32_ENCODE -> {
                byte[] in = Codecs.bytesOf(eval(args.get(0).expr(), slots));
                meter.bytes(in.length);
                return text(c, Toolkit.base32Encode(in));
            }
            case BASE32_DECODE -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                meter.bytesOneByOne(s.len);
                byte[] out = Toolkit.base32Decode(s.b, s.len);
                if (out == null) return option(null);
                return option(new StrV(Arrays.copyOf(out, s.b.length), out.length));
            }
            case IS_IP, IS_PUBLIC_IP, IS_UUID -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                meter.bytes(Math.min(s.len, 64));
                return switch (c.builtin) {
                    case IS_IP -> Toolkit.parseIp(s.b, s.len) != null;
                    case IS_PUBLIC_IP -> Toolkit.isPublicIp(s.b, s.len);
                    default -> Toolkit.isUuid(s.b, s.len);
                };
            }
            case CIDR_CONTAINS -> {
                StrV net = (StrV) eval(args.get(0).expr(), slots);
                StrV ip = (StrV) eval(args.get(1).expr(), slots);
                meter.bytes(Math.min(net.len, 64) + Math.min(ip.len, 64));
                byte[] parsed = Toolkit.parseCidr(net.b, net.len);
                if (parsed == null) {
                    throw new Trap(Code.R0013, c.span, "cidr_contains() needs a network such as 10.0.0.0/8 or fd00::/8");
                }
                return Toolkit.cidrContains(parsed, ip.b, ip.len);
            }
            case GLOB_MATCH -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                StrV p = (StrV) eval(args.get(1).expr(), slots);
                meter.bytes(Math.min(p.len, Toolkit.GLOB_MAX + 1));
                Toolkit.Glob g = Toolkit.compileGlob(p.b, p.len);
                if (g.problem() != null) throw new Trap(Code.R0013, c.span, "glob_match() pattern is not valid: " + g.problem());
                meter.units(8L * s.len * (g.kind().length + 1));
                return Toolkit.globMatch(g, s.b, s.len);
            }
            case EDIT_DISTANCE -> {
                StrV a = (StrV) eval(args.get(0).expr(), slots);
                StrV b = (StrV) eval(args.get(1).expr(), slots);
                meter.units(8L * (a.len + 1) * (b.len + 1));
                return Toolkit.editDistance(a.b, a.len, b.b, b.len);
            }
            case UUID_V5 -> {
                StrV ns = (StrV) eval(args.get(0).expr(), slots);
                byte[] name = Codecs.bytesOf(eval(args.get(1).expr(), slots));
                meter.bytes(name.length + 128);
                if (!Toolkit.isUuid(ns.b, ns.len)) throw new Trap(Code.R0013, c.span, "uuid_v5() needs a UUID as its namespace");
                return new StrV(Toolkit.uuidV5(ns.b, name), 36);
            }
            case JSON_LEN -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                StrV p = (StrV) eval(args.get(1).expr(), slots);
                long n = WebText.jsonLen(s, p, meter);
                return option(n < 0 ? null : n);
            }
            case JSON_KEYS -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                StrV p = (StrV) eval(args.get(1).expr(), slots);
                Type.ListT lt = (Type.ListT) optionPayload(c);
                int kcap = ((Type.Str) lt.elem()).cap();
                List<byte[]> keys = WebText.jsonKeys(s, p, kcap, lt.cap(), meter);
                if (keys == null) return option(null);
                meter.slots(lt.cap());
                Object[] items = new Object[lt.cap()];
                for (int i = 0; i < keys.size(); i++) {
                    meter.bytes(kcap);
                    items[i] = new StrV(Arrays.copyOf(keys.get(i), kcap), keys.get(i).length);
                }
                return option(new ListV(items, keys.size()));
            }
            case QUERY_SET -> {
                StrV url = (StrV) eval(args.get(0).expr(), slots);
                StrV key = (StrV) eval(args.get(1).expr(), slots);
                StrV value = (StrV) eval(args.get(2).expr(), slots);
                byte[] out = WebText.querySet(url, key, value, meter);
                if (out == null) throw new Trap(Code.R0013, c.span, "query_set() needs a URL, as url_scheme reads one");
                return text(c, out);
            }
            case URL_JOIN -> {
                StrV base = (StrV) eval(args.get(0).expr(), slots);
                StrV ref = (StrV) eval(args.get(1).expr(), slots);
                byte[] out = WebText.urlJoin(base, ref, meter);
                if (out == null) return option(null);
                return option(new StrV(Arrays.copyOf(out, ((Type.Str) optionPayload(c)).cap()), out.length));
            }
            case PARSE_DURATION -> {
                StrV s = (StrV) eval(args.get(0).expr(), slots);
                meter.bytes(s.len);
                long[] out = new long[1];
                return option(Toolkit.parseDuration(s.b, s.len, out) ? (Object) out[0] : null);
            }
            case FORMAT_DURATION -> {
                return text(c, Toolkit.formatDuration(num(c, 0, slots)));
            }
            case FORMAT_TIME -> {
                long t = num(c, 0, slots);
                if (t < 0 || t >= 86400) throw new Trap(Code.R0013, c.span, "format_time() needs 0 to 86399 seconds, found " + t);
                return new StrV(Toolkit.formatTime(t), 8);
            }
            case TRY_CONVERT -> {
                Expr x = args.get(0).expr();
                Object v = eval(x, slots);
                Type to = optionPayload(c);
                if (to instanceof Type.Str st) {
                    StrV s = (StrV) v;
                    if (s.len > st.cap()) return option(null);
                    meter.bytes(st.cap());
                    return option(new StrV(Arrays.copyOf(s.b, st.cap()), s.len));
                }
                if (to instanceof Type.ListT lt) {
                    ListV l = (ListV) v;
                    if (l.len > lt.cap()) return option(null);
                    meter.slots(lt.cap());
                    meter.elements(l.len);
                    Object[] items = new Object[lt.cap()];
                    for (int i = 0; i < l.len; i++) items[i] = Values.copy(l.items[i], meter);
                    return option(new ListV(items, l.len));
                }
                try {
                    return option(convert(new Convert(c.span, Type.kind(to), x), v));
                } catch (Trap t) {
                    if (t.code != Code.R0009) throw t;
                    return option(null);
                }
            }
            case SWAP_BYTES -> {
                PrimKind k = Type.kind(c.type);
                long v = num(c, 0, slots);
                long r = 0;
                for (int j = 0; j < k.bits / 8; j++) r = r << 8 | (v >>> (8 * j) & 0xff);
                return IntOps.truncate(k, r);
            }
            case READ_LE, READ_BE -> {
                return readBytes(c, c.builtin == Builtin.READ_LE, slots);
            }
            case PUSH_LE, PUSH_BE -> {
                Object container = ref(args.get(0).expr(), slots).get();
                Expr x = args.get(1).expr();
                long v = (Long) eval(x, slots);
                int size = Type.kind(x.type).bits / 8;
                boolean le = c.builtin == Builtin.PUSH_LE;
                int len = length(container);
                int cap = container instanceof StrV s ? s.b.length : ((ListV) container).items.length;
                if (size > cap - len) {
                    throw new Trap(Code.R0004, c.span, c.name + "() adds " + size + " bytes to " + len + " of capacity " + cap,
                        TrapHints.extendFull(text(args.get(0).expr().span)));
                }
                meter.bytes(size);
                for (int j = 0; j < size; j++) {
                    long b = v >>> (8 * (le ? j : size - 1 - j)) & 0xff;
                    if (container instanceof StrV s) {
                        s.b[s.len++] = (byte) b;
                    } else {
                        ListV l = (ListV) container;
                        l.items[l.len++] = b;
                    }
                }
                return null;
            }
            default -> throw new IllegalStateException(c.builtin.name);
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
    private static boolean succeeded(Type t, EnumV e) {
        String name = ((Type.EnumT) t).decl().variants.get(e.tag).name;
        return name.equals("Some") || name.equals("Ok");
    }

    /** Option.Some(v), or Option.None for null. */
    private static EnumV option(Object v) {
        return v == null ? new EnumV(0, new Object[0]) : new EnumV(1, new Object[] {v});
    }

    /**
     * Calls the function passed to a builtin such as any or sort_by (c.fnArg) with the given elements, and returns its
     * result. Like a call written in the program, it is charged where it is made.
     */
    private boolean test(Call c, Object... values) {
        return (Boolean) apply(c, values);
    }

    /**
     * Whether a comes before b in a heap: by the function passed to heap_push or heap_pop, or else in the order of sort.
     * Each comparison costs an element, as a probe of sort_by does.
     */
    private boolean heapBefore(Call c, Object a, Object b, Type elem) {
        meter.elements(1);
        return c.fnArg != null || c.fnArgLocal != null ? test(c, a, b) : Stdlib.compare(a, b, elem, meter) < 0;
    }

    /** Calls the function passed to fold or transform (c.fnArg) with the given values, and returns its result. */
    private Object apply(Call c, Object... values) {
        FnDecl f = c.fnArg != null ? c.fnArg : fnArgValue;
        Object[] a = new Object[f.locals.size()];
        for (int i = 0, n = f.params.size(); i < n; i++) a[i] = Values.coerce(values[i], f.paramVars.get(i).type, meter);
        Span caller = meter.at();
        Object result = invokeIn(f, a, c.span);
        meter.at(caller);
        return result;
    }

    /**
     * Whether min or max of a and b is b: b < a or b > a, so that a NaN, or an equal value, gives a, as in the C
     * backend.
     */
    private static boolean takesSecond(Builtin which, Type t, Object a, Object b) {
        boolean min = which == Builtin.MIN;
        return Type.isFloat(t) ? (min ? (Double) b < (Double) a : (Double) b > (Double) a)
            : Integer.signum(IntOps.compareAny(Type.kind(t), b, a)) == (min ? -1 : 1);
    }
}
