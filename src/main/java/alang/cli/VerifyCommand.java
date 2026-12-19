package alang.cli;

import alang.diag.Source;
import alang.util.Json;
import alang.verify.Verifier;
import alang.verify.VerifyReport;
import java.util.*;

/**
 * `alang verify`: proves, for every input, that the program's run-time checks never fail (see {@link Verifier}), and
 * names each one it could not prove, with a counterexample where the prover found one. Part of {@link Main}, which
 * parses its options.
 */
final class VerifyCommand {
    private final Main cli;

    VerifyCommand(Main cli) {
        this.cli = cli;
    }

    int verify(Source src) {
        Frontend.Result r = cli.compile(src);
        Map<String, Object> j = Json.obj("ok", false, "file", src.path);
        if (!cli.report(r, j)) return cli.failCompile(r, j);
        VerifyReport report = Verifier.verify(r.program());
        if (cli.json) {
            j.put("ok", report.allProved());
            j.put("checks", report.checkCount());
            j.put("proved", report.provedCount());
            List<Object> fns = new ArrayList<>();
            for (VerifyReport.Function f : report.functions) {
                List<Object> checks = new ArrayList<>();
                for (VerifyReport.Check c : f.checks()) {
                    Map<String, Object> cj = Json.obj("line", c.span().line(), "column", c.span().col(), "code", c.code().name(),
                        "check", c.what(), "proved", c.proved());
                    if (!c.proved()) cj.put("fails", c.status() == VerifyReport.Status.FAILS);
                    if (c.span().file() != null && c.span().file() != src) cj.put("file", c.span().file().path);
                    if (!c.proved()) cj.put("counterexample", c.counterexample().isEmpty() ? null : new LinkedHashMap<String, Object>(c.counterexample()));
                    checks.add(cj);
                }
                fns.add(Json.obj("name", f.fn().name, "line", f.fn().span.line(), "checks", checks));
            }
            j.put("functions", fns);
            Main.line(cli.out, Json.write(j));
            return report.allProved() ? 0 : 1;
        }
        for (VerifyReport.Function f : report.functions) {
            if (f.checks().isEmpty()) continue;
            Main.line(cli.out, "fn " + f.fn().name + ": " + f.proved() + " of " + f.checks().size() + " check(s) proved");
            for (VerifyReport.Check c : f.checks()) {
                if (c.proved()) continue;
                boolean fails = c.status() == VerifyReport.Status.FAILS;
                Main.line(cli.out, "  " + c.span().where(src) + ": " + c.code().name() + (fails ? " fails: " : " not proved: ") + c.what());
                if (!c.counterexample().isEmpty()) {
                    StringJoiner sj = new StringJoiner(", ");
                    for (Map.Entry<String, String> e : c.counterexample().entrySet()) sj.add(e.getKey() + " = " + e.getValue());
                    Main.line(cli.out, "    counterexample: " + sj + (fails ? " (a call with these arguments traps here)" : ""));
                }
            }
        }
        long unproved = report.checkCount() - report.provedCount();
        long failing = report.functions.stream().flatMap(f -> f.checks().stream())
            .filter(c -> c.status() == VerifyReport.Status.FAILS).count();
        Main.line(cli.out, "verify: " + report.provedCount() + " of " + report.checkCount() + " check(s) proved"
            + (unproved == 0 ? "" : "; " + unproved + " not proved") + (failing == 0 ? "" : ", of which " + failing + " fail"));
        return unproved == 0 ? 0 : 1;
    }
}
