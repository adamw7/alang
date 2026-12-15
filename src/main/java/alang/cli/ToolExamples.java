package alang.cli;

import alang.ast.Ast.*;
import alang.diag.Source;
import alang.interp.*;
import alang.types.Type;
import alang.util.Json;
import java.io.OutputStream;
import java.util.*;

/**
 * Example arguments for a tool, taken from the program's own tests: each call of the tool in a `test`
 * block whose arguments are all constants, as long as the call returns a result without a trap. A call
 * that passes the contract also fits the input schema, which only repeats parts of the contract, so every
 * example is one the Messages API accepts (it rejects a request whose `input_examples` break the schema). A tool that
 * takes a Secret<T> has none.
 */
final class ToolExamples {
    private ToolExamples() {}

    /** At most this many examples per tool: each one costs prompt tokens on every request. */
    static final int MAX = 3;

    /** Up to {@link #MAX} distinct examples, in the order the tests make the calls. */
    static List<Object> of(FnDecl tool, Program program, Source src, long maxSteps) {
        List<Object> examples = new ArrayList<>();
        // None for a tool that takes a secret: an example would show the model the secret a test passes.
        if (tool.paramVars.stream().anyMatch(p -> Type.holdsSecret(p.type))) return examples;
        Set<String> seen = new HashSet<>();
        for (TestDecl t : program.itemsOf(TestDecl.class)) {
            // A test that expects a trap shows how to call a tool wrongly.
            if (t.expectedTrap != null) continue;
            for (Call c : callsIn(t.body)) {
                if (examples.size() == MAX) return examples;
                if (c.fn != tool || !c.args.stream().allMatch(a -> ToolDefinitions.isConstant(a.expr()))) continue;
                Map<String, Object> example = example(tool, c, t, src, maxSteps);
                if (example != null && seen.add(Json.write(example))) examples.add(example);
            }
        }
        return examples;
    }

    /**
     * The arguments of {@code c} as a JSON object, or null if the call traps or its result is not JSON. It runs as in
     * test {@code t}, with the functions the test binds its host fns to.
     */
    private static Map<String, Object> example(FnDecl tool, Call c, TestDecl t, Source src, long maxSteps) {
        Object[] args = new Object[tool.paramVars.size()];
        Map<String, Object> json = new LinkedHashMap<>();
        try {
            for (int i = 0; i < args.length; i++) {
                LocalVar p = tool.paramVars.get(i);
                args[i] = Values.coerce(Interpreter.evalConst(c.args.get(i).expr()), p.type, new Meter(0));
                // An argument the call leaves out to its default, the example leaves out too.
                if (c.given < 0 || i < c.given) json.put(p.name, JsonValues.toJson(args[i], p.type));
            }
            Interpreter in = new Interpreter(src, OutputStream.nullOutputStream(), maxSteps);
            in.bind(t.hosts);
            Object result = in.call(tool, args, c.span);
            if (!(tool.ret instanceof Type.Void)) JsonValues.toJson(result, tool.ret);
        } catch (Trap | JsonValues.EncodeException unusable) {
            return null;
        }
        return json;
    }

    // ------------------------------------------------------------------ the calls in a test, in order

    /** Every call in {@code b}, of functions and builtins alike, in the order they are evaluated. */
    static List<Call> callsIn(Block b) {
        List<Call> out = new ArrayList<>();
        calls(b, out);
        return out;
    }

    private static void calls(Block b, List<Call> out) {
        for (Stmt s : b.stmts()) calls(s, out);
    }

    private static void calls(Stmt s, List<Call> out) {
        s.forEachPart(e -> calls(e, out), b -> calls(b, out));
    }

    /** Arguments are evaluated before the call, so the calls inside them come first. */
    private static void calls(Expr e, List<Call> out) {
        switch (e) {
            case LoopExpr l -> {
                calls(l.loop, out);
                calls(l.otherwise, out);
            }
            case Lambda l -> calls(l.fn.body, out);
            default -> {
                for (Expr x : e.parts()) calls(x, out);
                if (e instanceof Call c) out.add(c);
            }
        }
    }
}
