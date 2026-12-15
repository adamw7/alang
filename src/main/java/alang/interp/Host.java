package alang.interp;

import alang.util.Json;
import java.util.*;

/**
 * Answers the calls of a program's `host fn`s: the one way an ALang run reaches the world. A call sends the host fn's
 * name and its arguments, as a JSON object of the parameters, and gets back the JSON of its result, which the
 * interpreter checks against the host fn's type. A run records every call it makes ({@link Interpreter#hostCalls}), so
 * the same arguments and the same replies give the same run: {@link #replay} answers from such a record. A record shows
 * no secret ({@link JsonValues#redacted}), so a replay answers one with a value that holds nothing.
 */
@FunctionalInterface
public interface Host {
    /**
     * The reply to a call: parsed JSON ({@link Json#parse}) of the host fn's result type, or null for one without a
     * result.
     *
     * @param name the host fn
     * @param args the arguments, parsed JSON: an object with one entry per parameter, in order
     * @throws Failure when there is no reply; the call traps with R0015 and the message
     */
    Object call(String name, Map<String, Object> args);

    /**
     * As {@link #call(String, Map)}, also given the arguments as the run's record shows them, {@code shown}: each secret
     * in them redacted ({@link JsonValues#redacted}). A replay compares and quotes these, never the secrets.
     */
    default Object call(String name, Map<String, Object> args, Map<String, Object> shown) {
        return call(name, args);
    }

    /**
     * As {@link #call(String, Map, Map)}; {@code secret} says that the host fn's parameters or its result may hold a
     * secret. Then a {@link Failure}'s message must quote nothing the host was sent or answered: no reply that is not
     * JSON (it may be the secret), no standard error or exception message (which may echo the arguments). It goes to
     * whoever made the call, and to logs, where the secret must not.
     */
    default Object call(String name, Map<String, Object> args, Map<String, Object> shown, boolean secret) {
        return call(name, args, shown);
    }

    /**
     * Whether the person allows a call of host fn {@code name}, declared `confirm`, asked before the call with its
     * arguments as the run's record shows them ({@code shown}: no secret). False declines it, and the run traps (R0018)
     * without asking the host. No one is asked by default: every such call is declined.
     */
    default boolean approve(String name, Map<String, Object> shown) {
        return false;
    }

    /** This host, whose calls of host fns declared `confirm` {@code approver} approves or declines. */
    default Host approving(java.util.function.BiPredicate<String, Map<String, Object>> approver) {
        Host self = this;
        return new Host() {
            @Override
            public Object call(String name, Map<String, Object> args) {
                return self.call(name, args);
            }

            @Override
            public Object call(String name, Map<String, Object> args, Map<String, Object> shown) {
                return self.call(name, args, shown);
            }

            @Override
            public Object call(String name, Map<String, Object> args, Map<String, Object> shown, boolean secret) {
                return self.call(name, args, shown, secret);
            }

            @Override
            public boolean approve(String name, Map<String, Object> shown) {
                return approver.test(name, shown);
            }
        };
    }

    /** A call that got no reply. */
    final class Failure extends RuntimeException {
        public Failure(String message) {
            super(message);
        }
    }

    /** A host that answers no call: the default, where nothing provides one. */
    Host NONE = (name, args) -> {
        throw new Failure("nothing answers host fn `" + name + "` here: in a test, bind it with `test \"...\" with " + name
            + " = some_fn { }`; for run, call or serve, pass --hosts FILE or --replay FILE");
    };

    /**
     * A host that answers from {@code calls}, the "host_calls" a run recorded: each call must be the next one recorded,
     * with the same name and arguments, and gets its reply (or its recorded failure). Not thread-safe: one per run.
     */
    static Host replay(List<?> calls) {
        int[] next = {0};
        int[] asked = {0};
        return new Host() {
            @Override
            public boolean approve(String name, Map<String, Object> shown) {
                // Answered as recorded: the next record that says whether a call was approved.
                while (asked[0] < calls.size()) {
                    if (calls.get(asked[0]++) instanceof Map<?, ?> rec && rec.get("approved") instanceof Boolean ok) {
                        return ok && name.equals(rec.get("fn"));
                    }
                }
                return false;
            }

            @Override
            public Object call(String name, Map<String, Object> args) {
                return call(name, args, args);
            }

            @Override
            public Object call(String name, Map<String, Object> args, Map<String, Object> shown) {
                return replayed(calls, next, name, shown);
            }
        };
    }

    /** The reply the next call of a recording, {@code calls} from {@code next[0]}, gives a call of {@code name}. */
    private static Object replayed(List<?> calls, int[] next, String name, Map<String, Object> args) {
        // A call that was declined never reached the host: its record answers nothing.
        while (next[0] < calls.size() && calls.get(next[0]) instanceof Map<?, ?> rec && Boolean.FALSE.equals(rec.get("approved"))) {
            next[0]++;
        }
        int i = next[0]++;
        String call = name + "(" + Json.write(args) + ")";
        if (i >= calls.size()) {
            throw new Failure("the recording has " + calls.size() + " call(s), and this run makes more: call " + (i + 1)
                + " is " + call);
        }
        if (!(calls.get(i) instanceof Map<?, ?> rec) || !(rec.get("fn") instanceof String fn)) {
            throw new Failure("call " + (i + 1) + " of the recording is not {\"fn\": ..., \"args\": ..., \"result\": ...}");
        }
        String recorded = fn + "(" + Json.write(rec.get("args")) + ")";
        if (!fn.equals(name) || !sameArgs(rec.get("args"), args)) {
            throw new Failure("call " + (i + 1) + " is " + call + ", but the recording has " + recorded);
        }
        if (rec.get("error") instanceof String error) throw new Failure(error);
        // Every call recorded has its reply, null included, or its error: a record with neither, as one whose
        // "result" is misspelled, would otherwise answer null.
        if (!rec.containsKey("result")) {
            throw new Failure("call " + (i + 1) + " of the recording, " + recorded + ", has neither a \"result\" nor an \"error\"");
        }
        return rec.get("result");
    }

    /**
     * Whether the arguments of a call are those {@code recorded}: the same JSON, but where the record shows a secret
     * ({@link JsonValues#REDACTED}), whose value it does not hold, any value.
     */
    private static boolean sameArgs(Object recorded, Object given) {
        if (JsonValues.isRedacted(recorded)) return true;
        if (recorded instanceof Map<?, ?> r && given instanceof Map<?, ?> g) {
            if (!r.keySet().equals(g.keySet())) return false;
            for (Object k : r.keySet()) if (!sameArgs(r.get(k), g.get(k))) return false;
            return true;
        }
        if (recorded instanceof List<?> r && given instanceof List<?> g) {
            if (r.size() != g.size()) return false;
            for (int i = 0; i < r.size(); i++) if (!sameArgs(r.get(i), g.get(i))) return false;
            return true;
        }
        return Json.write(recorded).equals(Json.write(given));
    }
}
