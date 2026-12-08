package alang.check;

import alang.ast.Ast.*;
import alang.diag.*;
import java.util.*;

/**
 * What a function may ask of the host: the host fns a call of it reaches, through the functions it calls, those it
 * passes as values and theirs (SPEC §10.4). A function declared with `uses` reaches only the host fns it lists (E0804),
 * and each it lists it reaches (W0308).
 */
public final class Capabilities {
    private Capabilities() {}

    /**
     * The host fns a call of {@code f} may reach, by name, each with the chain of functions that leads to it from
     * {@code f}: f, the functions between, then the host fn. A function bound to a host fn in a test is not followed:
     * outside that test the host answers.
     */
    public static SortedMap<String, List<FnDecl>> reach(FnDecl f) {
        Map<Routine, Routine> from = new HashMap<>();
        Deque<Routine> work = new ArrayDeque<>(List.of(f));
        from.put(f, null);
        SortedMap<String, List<FnDecl>> hosts = new TreeMap<>();
        while (!work.isEmpty()) {
            Routine r = work.removeFirst();
            if (r instanceof FnDecl fd && fd.host) {
                List<FnDecl> chain = new ArrayList<>();
                for (Routine x = r; x != null; x = from.get(x)) chain.add(0, (FnDecl) x);
                hosts.putIfAbsent(fd.name, chain);
                continue;
            }
            List<FnDecl> next = new ArrayList<>(r.callees);
            next.addAll(r.fnValues);
            for (FnDecl g : next) {
                if (!from.containsKey(g)) {
                    from.put(g, r);
                    work.addLast(g);
                }
            }
        }
        return hosts;
    }

    /** E0804 for each host fn a function with `uses` reaches but does not list; W0308 for each it lists but never reaches. */
    static void check(Program program, Diagnostics diags) {
        for (FnDecl f : program.itemsOf(FnDecl.class)) {
            if (f.uses == null || f.host || f.origin != null) continue;
            SortedMap<String, List<FnDecl>> reached = reach(f);
            Set<FnDecl> found = new HashSet<>();
            for (List<FnDecl> chain : reached.values()) {
                FnDecl h = chain.get(chain.size() - 1);
                found.add(h);
                if (f.usesFns.contains(h)) continue;
                List<String> names = new ArrayList<>();
                for (FnDecl g : chain) names.add(g.origin != null ? g.origin.name : g.name);
                List<String> listed = new ArrayList<>();
                for (UsedFn u : f.uses) listed.add(u.qualifier() == null ? u.name() : u.qualifier() + "." + u.name());
                listed.add(h.name);
                diags.error(Code.E0804, f.nameSpan, (f.tool ? "tool `" : "function `") + f.name + "` reaches host fn `" + h.name
                        + "`, which its `uses` does not list: " + String.join(" -> ", names),
                    "if it should, list it: uses " + String.join(", ", listed) + "; if not, stop calling it");
            }
            for (int i = 0; i < f.usesFns.size(); i++) {
                FnDecl h = f.usesFns.get(i);
                if (found.contains(h)) continue;
                UsedFn u = null;
                for (UsedFn x : f.uses) {
                    if (x.name().equals(h.name)) u = x;
                }
                diags.warning(Code.W0308, u == null ? f.nameSpan : u.span(), "`" + f.name + "` lists host fn `" + h.name
                    + "` in `uses`, but never reaches it", "remove it from `uses`: the clause grants what it lists");
            }
        }
    }
}
