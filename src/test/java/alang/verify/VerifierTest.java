package alang.verify;

import static org.junit.jupiter.api.Assertions.*;

import alang.Harness;
import alang.ast.Ast.FnDecl;
import alang.ast.Ast.LocalVar;
import alang.cli.Frontend;
import alang.interp.Interpreter;
import alang.interp.Trap;
import alang.types.PrimKind;
import alang.types.Type;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;
import org.junit.jupiter.api.*;

/**
 * The verifier must be sound: a check it calls proved never traps. Each test here runs programs and holds every
 * trap against the report, so a proof that is wrong shows up as a trap at a proved check.
 */
class VerifierTest {

    /** The programs the soundness tests run: every conformance test, example and verify golden file. */
    private static List<Path> programs() {
        List<Path> files = new ArrayList<>(Harness.files("tests/run", ".al"));
        files.addAll(Harness.files("examples", ".al"));
        files.addAll(Harness.files("tests/verify", ".al"));
        return files;
    }

    private static Frontend.Result compile(Path p) {
        Frontend.Result r = Harness.compile(p);
        assertTrue(r.ok(), () -> r.diags().renderText());
        return r;
    }

    /**
     * The places where {@code report} proved every check, each as the code a trap there would have and its span. A
     * place can hold more than one check: an `ensures` is checked at each return, and a trap names only the clause.
     */
    private static Set<String> proved(VerifyReport report) {
        Set<String> out = new HashSet<>();
        Set<String> open = new HashSet<>();
        for (VerifyReport.Function f : report.functions) {
            for (VerifyReport.Check c : f.checks()) {
                (c.proved() ? out : open).add(key(c.code(), c.span()));
            }
        }
        out.removeAll(open);
        return out;
    }

    private static String key(alang.diag.Code code, alang.diag.Span span) {
        return code + "@" + (span.file() == null ? "?" : span.file().path) + ":" + span + "+" + span.length();
    }

    private static void mustNotBeProved(Set<String> proved, Trap t, String what) {
        assertFalse(proved.contains(key(t.code, t.span)),
            () -> "the verifier proved the check that traps here: " + t.code + " at " + t.span + " (" + what + "): "
                + t.getMessage());
    }

    /** A trap of a run of the program's main or tests is never at a check the verifier proved. */
    @TestFactory
    Stream<DynamicTest> noTrapAtAProvedCheck() {
        return programs().stream().map(p -> Harness.dynamicTest(p.toString(), () -> {
            Frontend.Result r = compile(p);
            Set<String> proved = proved(Verifier.verify(r.program()));
            if (r.program().function("main") != null) {
                Harness.Run run = Harness.runMain(r, Harness.input(p));
                if (run.trap() != null) mustNotBeProved(proved, run.trap(), "main");
            }
            for (alang.ast.Ast.TestDecl t : r.program().itemsOf(alang.ast.Ast.TestDecl.class)) {
                try {
                    new Interpreter(r.diags().source(), OutputStream.nullOutputStream(), Interpreter.DEFAULT_MAX_STEPS)
                        .runTest(t);
                } catch (Trap trap) {
                    mustNotBeProved(proved, trap, "test " + t.name);
                }
            }
        }));
    }

    /** The arguments to try for a parameter of kind {@code k}: the edges of its range and small numbers. */
    private static List<Object> samples(PrimKind k) {
        if (k == PrimKind.BOOL) return List.of(false, true);
        List<Object> out = new ArrayList<>();
        Set<BigInteger> seen = new LinkedHashSet<>();
        for (BigInteger v : List.of(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE.negate(), BigInteger.TWO,
            BigInteger.valueOf(7), BigInteger.valueOf(-100), BigInteger.valueOf(255), k.min(), k.min().add(BigInteger.ONE),
            k.max(), k.max().subtract(BigInteger.ONE))) {
            if (k.fits(v) && seen.add(v)) out.add(k.wide() ? v : (Object) v.longValue());
        }
        return out;
    }

    /** At most this many calls per function, so that a function of many parameters stays quick. */
    private static final int MAX_CALLS = 400;

    /**
     * Calling any function whose parameters are integers and bools with edge values (zero, one, the ends of the
     * type's range) never traps at a check the verifier proved. A call whose arguments break the function's own
     * {@code requires} traps at the call, which no check of the report names.
     */
    @TestFactory
    Stream<DynamicTest> edgeArgumentsNeverTrapAtAProvedCheck() {
        return programs().stream().map(p -> Harness.dynamicTest(p.toString(), () -> {
            Frontend.Result r = compile(p);
            Set<String> proved = proved(Verifier.verify(r.program()));
            for (FnDecl fn : r.program().itemsOf(FnDecl.class)) {
                List<List<Object>> choices = new ArrayList<>();
                for (LocalVar v : fn.paramVars) {
                    PrimKind k = Type.kind(v.type);
                    if (k == null || k.isFloat) {
                        choices = null;
                        break;
                    }
                    choices.add(samples(k));
                }
                if (choices == null || fn.body == null) continue;
                int[] at = new int[choices.size()];
                for (int calls = 0; calls < MAX_CALLS; calls++) {
                    Object[] args = new Object[at.length];
                    for (int i = 0; i < at.length; i++) args[i] = choices.get(i).get(at[i]);
                    try {
                        new Interpreter(fn.span.file(), OutputStream.nullOutputStream(), 100_000).call(fn, args, fn.span);
                    } catch (Trap t) {
                        mustNotBeProved(proved, t, fn.name + Arrays.toString(args));
                    } catch (RuntimeException e) {
                        break; // a parameter this harness cannot pass as a plain value, such as a `mut` one
                    }
                    int i = 0;
                    while (i < at.length && ++at[i] == choices.get(i).size()) at[i++] = 0;
                    if (i == at.length) break;
                }
            }
        }));
    }

    /** The report does not depend on the run: verifying the same program twice gives the same checks in order. */
    @Test
    void theReportIsTheSameEveryTime() {
        for (Path p : Harness.files("tests/verify", ".al")) {
            assertEquals(describe(Verifier.verify(compile(p).program())), describe(Verifier.verify(compile(p).program())),
                p.toString());
        }
    }

    private static String describe(VerifyReport report) {
        StringBuilder sb = new StringBuilder();
        for (VerifyReport.Function f : report.functions) {
            sb.append(f.fn().name).append('\n');
            for (VerifyReport.Check c : f.checks()) {
                sb.append(c.span()).append(' ').append(c.code()).append(' ').append(c.status()).append(' ')
                    .append(c.what()).append(' ').append(c.counterexample()).append('\n');
            }
        }
        return sb.toString();
    }

    /** Each counterexample the report says fails does trap, with its code, where the check is. */
    @Test
    void aFailingCheckReallyFails() {
        int fails = 0;
        for (Path p : Harness.files("tests/verify", ".al")) {
            for (VerifyReport.Function f : Verifier.verify(compile(p).program()).functions) {
                for (VerifyReport.Check c : f.checks()) {
                    if (c.status() != VerifyReport.Status.FAILS) continue;
                    fails++;
                    Object[] args = new Object[f.fn().paramVars.size()];
                    for (int i = 0; i < args.length; i++) {
                        LocalVar v = f.fn().paramVars.get(i);
                        PrimKind k = Type.kind(v.type);
                        String value = c.counterexample().get(v.name);
                        assertNotNull(value, () -> "no value for " + v.name + " in " + c);
                        args[i] = k == PrimKind.BOOL ? (Object) Boolean.parseBoolean(value)
                            : k.wide() ? (Object) new BigInteger(value) : (Object) Long.parseLong(value);
                    }
                    Trap t = assertThrows(Trap.class, () -> new Interpreter(f.fn().span.file(),
                        OutputStream.nullOutputStream(), 1_000_000).call(f.fn(), args, f.fn().span), c::toString);
                    assertEquals(c.code(), t.code, c::toString);
                    assertEquals(c.span(), t.span, c::toString);
                }
            }
        }
        assertTrue(fails >= 10, "the golden programs show at least ten failing checks, found " + fails);
    }
}
