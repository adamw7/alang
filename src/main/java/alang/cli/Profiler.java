package alang.cli;

import alang.ast.Ast.*;
import alang.interp.Debugger;
import alang.interp.Frame;
import alang.interp.Interpreter;
import alang.interp.Trap;
import java.util.*;

/**
 * `alang profile`: where a run spends its steps, the deterministic cost that the step budget limits (SPEC §10). Between
 * two statements, the steps the run took are charged to the function the first ran in: its own steps. A function's
 * steps in all are its own and those of the functions it calls. A generic function's copies count as the function.
 * Recursion is banned, so a function is on the stack at most once, and its steps in all are never counted twice.
 */
final class Profiler implements Debugger {
    private final Interpreter in;

    /** What one function (or test) cost: the calls of it, its own steps, and its steps in all. */
    static final class Cost {
        final String name;
        long calls;
        long self;
        long total;

        Cost(String name) {
            this.name = name;
        }
    }

    private record Active(Frame frame, Cost cost, long entered) {}

    private final Map<String, Cost> costs = new LinkedHashMap<>();
    private final Deque<Active> stack = new ArrayDeque<>();
    private long last;

    Profiler(Interpreter in) {
        this.in = in;
    }

    @Override
    public void statement(Stmt s, boolean lineStart, Frame top, int depth) {
        long now = in.steps();
        if (!stack.isEmpty()) stack.peek().cost.self += now - last;
        last = now;
        if (stack.size() == depth && !stack.isEmpty() && stack.peek().frame == top) return;
        // The stack the run has now: the calls that returned are gone, and those made since, a host fn's frame among
        // them (which runs no statement of its own), are on it.
        List<Frame> frames = new ArrayList<>(in.frames());
        Collections.reverse(frames);
        int same = 0;
        Iterator<Active> it = stack.descendingIterator();
        while (it.hasNext() && same < frames.size() && it.next().frame == frames.get(same)) same++;
        while (stack.size() > same) pop(now);
        for (int i = same; i < frames.size(); i++) {
            Cost c = costs.computeIfAbsent(name(frames.get(i).routine()), Cost::new);
            c.calls++;
            stack.push(new Active(frames.get(i), c, now));
        }
    }

    @Override
    public void trap(Trap t, List<Frame> frames) {}

    @Override
    public boolean readsScope() {
        return false;
    }

    private void pop(long now) {
        Active a = stack.pop();
        a.cost.total += now - a.entered;
    }

    /** Ends the run: what the last statement took is charged, and the calls still open are closed. */
    void finish() {
        long now = in.steps();
        if (!stack.isEmpty()) stack.peek().cost.self += now - last;
        last = now;
        while (!stack.isEmpty()) pop(now);
    }

    private static String name(Routine r) {
        if (r instanceof TestDecl t) return "test \"" + t.name + "\"";
        FnDecl f = (FnDecl) r;
        return "fn " + (f.origin != null ? f.origin.name : f.name);
    }

    /** The costs, the largest own steps first, then by name. */
    List<Cost> costs() {
        List<Cost> out = new ArrayList<>(costs.values());
        out.sort(Comparator.comparingLong((Cost c) -> -c.self).thenComparing(c -> c.name));
        return out;
    }
}
