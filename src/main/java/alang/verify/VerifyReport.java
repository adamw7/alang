package alang.verify;

import alang.ast.Ast.FnDecl;
import alang.diag.Code;
import alang.diag.Span;
import java.util.*;

/** What `alang verify` found: for each function of the program, each check it reached, proved or not. */
public final class VerifyReport {
    /** Proved never to fail; not proved; or not proved, and a run with the counterexample's arguments fails it. */
    public enum Status { PROVED, UNPROVED, FAILS }

    /**
     * A run-time check that could trap with {@code code} at {@code span}: proved never to fail, or not proved, with the
     * parameter values of a case the prover could not rule out where it found one ({@code counterexample}, in the
     * order of the parameters; empty where it found none).
     */
    public record Check(Span span, Code code, String what, Status status, Map<String, String> counterexample) {
        public boolean proved() {
            return status == Status.PROVED;
        }
    }

    /** A function and its checks, in the order of the source. */
    public record Function(FnDecl fn, List<Check> checks) {
        public long proved() {
            return checks.stream().filter(Check::proved).count();
        }
    }

    public final List<Function> functions;

    VerifyReport(List<Function> functions) {
        this.functions = List.copyOf(functions);
    }

    public int checkCount() {
        return functions.stream().mapToInt(f -> f.checks.size()).sum();
    }

    public long provedCount() {
        return functions.stream().mapToLong(Function::proved).sum();
    }

    /** Whether every check of every function is proved. */
    public boolean allProved() {
        return provedCount() == checkCount();
    }
}
