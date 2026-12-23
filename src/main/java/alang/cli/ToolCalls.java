package alang.cli;

import alang.ast.Ast.*;
import alang.check.*;
import alang.diag.*;
import alang.interp.*;
import alang.types.Type;
import alang.util.*;
import java.io.*;
import java.math.*;
import java.nio.file.*;
import java.util.*;

/**
 * How a tool fn is called: its JSON arguments checked and converted, the run within the meter and host given, and
 * the report that `alang call` prints, an MCP tools/call answers and {@code alang.api.Program#call} returns. One
 * place, so that each of them reports the same call the same way.
 */
public final class ToolCalls {
    private ToolCalls() {}

    /**
     * Calls tool {@code f} with {@code arguments}, parsed JSON that should be an object holding each
     * parameter, and returns the report `alang call` prints: "ok", then "result" or "error", "stdout" and
     * "steps"; arguments that do not fit the parameters give a bad_arguments error, and no call. The call is
     * charged to {@code meter}, which holds its budget, and stops with a "timeout" or "cancelled" error when
     * another thread stops the meter.
     */
    static Map<String, Object> callTool(Source src, FnDecl f, Object arguments, Meter meter, Host host) {
        Object[] args;
        try {
            args = toolArguments(f, arguments);
        } catch (JsonValues.DecodeException e) {
            return badArguments(e.getMessage());
        }
        return runTool(src, f, args, meter, host);
    }

    /**
     * The values tool {@code f} is called with, decoded from {@code arguments}: parsed JSON that should be an
     * object holding each parameter, or leaving out one with a default value. Throws a DecodeException that
     * says what does not fit.
     */
    public static Object[] toolArguments(FnDecl f, Object arguments) {
        if (!(arguments instanceof Map<?, ?> m)) throw new JsonValues.DecodeException("arguments must be a JSON object");
        for (Object key : m.keySet()) {
            boolean known = f.paramVars.stream().anyMatch(p -> p.name.equals(key));
            if (!known) throw new JsonValues.DecodeException(key + ": unknown argument" + argumentHint(f, String.valueOf(key)));
        }
        Object[] args = new Object[f.params.size()];
        for (int i = 0; i < args.length; i++) {
            LocalVar p = f.paramVars.get(i);
            if (!m.containsKey(p.name) && f.defaults.get(i) != null) {
                args[i] = Values.copy(f.defaults.get(i).value, new Meter(0));
                continue;
            }
            if (!m.containsKey(p.name) && JsonValues.omittable(p.type)) {
                // An Option left out is Option.None, as null is.
                args[i] = JsonValues.none();
                continue;
            }
            if (!m.containsKey(p.name)) throw new JsonValues.DecodeException(p.name + ": missing argument of type " + p.type);
            args[i] = JsonValues.fromJson(m.get(p.name), p.type, p.name);
        }
        return args;
    }

    /** After an argument tool {@code f} does not have: the parameter that was probably meant, else all it takes. */
    private static String argumentHint(FnDecl f, String typed) {
        List<String> names = f.paramVars.stream().map(p -> p.name).toList();
        if (names.isEmpty()) return "; `" + f.name + "` takes no arguments";
        String guess = Spelling.closest(typed, names, typed.length());
        return guess != null ? " (did you mean `" + guess + "`?)" : "; `" + f.name + "` takes: " + String.join(", ", names);
    }

    /** The names of the program's tools, in the order it declares them. */
    static List<String> toolNames(Program p) {
        return p.itemsOf(FnDecl.class).stream().filter(f -> f.tool).map(f -> f.name).toList();
    }

    /** Why {@code name} cannot be called as a tool of {@code p}, with the tool that was probably meant and all there are. */
    public static String noSuchTool(Program p, String name) {
        List<String> tools = toolNames(p);
        String guess = Spelling.closest(name, tools, name.length());
        return (p.function(name) == null ? "no function `" + name + "`" : "`" + name + "` is not declared as `tool fn`")
            + (guess == null ? "" : " (did you mean `" + guess + "`?)") + "; available tools: " + tools;
    }

    /** The report of a call whose arguments do not fit its tool, which is therefore not made. */
    public static Map<String, Object> badArguments(String message) {
        return Json.obj("ok", false, "error", Json.obj("code", "bad_arguments", "message", message));
    }

    /**
     * Calls tool {@code f} with {@code args}, from {@link #toolArguments}, and returns the report `alang call`
     * prints, as {@link #callTool} does.
     */
    public static Map<String, Object> runTool(Source src, FnDecl f, Object[] args, Meter meter) {
        return runTool(src, f, args, meter, Host.NONE);
    }

    /**
     * {@link #runTool(Source, FnDecl, Object[], Meter)} with {@code host} answering the calls of host fns; the report
     * has "host_calls", each call it was asked, after "result" or "error" when there were any.
     */
    public static Map<String, Object> runTool(Source src, FnDecl f, Object[] args, Meter meter, Host host) {
        Map<String, Object> j = Json.obj("ok", false);  // set again below, where it keeps its place as the first key
        CappedOutput captured = new CappedOutput(Main.MAX_CAPTURED_OUTPUT);
        Interpreter in = new Interpreter(src, captured, meter);
        in.host(host);
        try {
            Object result = in.call(f, args, f.nameSpan);
            j.put("result", f.ret instanceof Type.Void ? null : JsonValues.toJson(result, f.ret));
        } catch (Trap t) {
            j.put("error", Main.trapJson(src, t));
        } catch (Stopped s) {
            j.put("error", Json.obj("code", s.code, "message", s.getMessage()));
        } catch (JsonValues.EncodeException e) {
            j.put("error", Json.obj("code", "bad_result", "message", e.messageAt("result")));
        }
        j.put("ok", !j.containsKey("error"));
        if (!in.hostCalls().isEmpty()) j.put("host_calls", in.hostCalls());
        Main.putStdout(j, captured);
        // The call's cost: the statements it ran and the data they went through, the same on every run (unless
        // it was stopped by the clock), as `run --json` reports.
        j.put("steps", in.steps());
        return j;
    }
}
