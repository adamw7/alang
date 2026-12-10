package alang.cli;

import alang.ast.Ast.*;
import alang.interp.JsonValues;
import alang.types.*;
import java.math.*;
import java.util.*;
import java.util.function.Predicate;

import static alang.cli.Fuzz.intOf;
import static alang.cli.Fuzz.integer;
import static alang.cli.Fuzz.map;

/**
 * The JSON values `alang fuzz` makes beyond its sweep of each type's limits: mutations of the inputs that reached code no
 * call had reached (each a small change of one part, within the type and its schema's bounds), and the shrinking of an
 * input that traps to a smaller one that traps at the same place. A seeded generator makes them, so they are the same on
 * every run.
 */
final class FuzzInputs {
    private FuzzInputs() {}

    /** The bytes a mutation inserts: letters, digits, separators, quotes, brackets, and characters beyond ASCII. */
    private static final String[] PIECES = {"a", "z", "A", "0", "9", "-", " ", ",", ";", ":", "\n", "\t", ".", "\"", "'",
        "{", "}", "[", "]", "(", ")", "=", "/", "\\", "é", "€", "😀", "1e9", "-1", "999999999999", "  ", ",,", "\n\n", "%", "#"};

    /**
     * The short str and character literals of the program's files, which a mutation inserts as often as the
     * {@link #PIECES}: a parser that looks for "#" or "=" is reached by inputs that hold them. In the order first written,
     * without repeats.
     */
    static List<String> dictionary(List<alang.diag.Source> files) {
        Set<String> out = new LinkedHashSet<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"((?:[^\"\\\\\n]|\\\\.){1,16})\"|'((?:[^'\\\\\n]|\\\\.))'")
            .matcher("");
        for (alang.diag.Source f : files) {
            m.reset(f.text);
            while (m.find() && out.size() < 64) {
                String lit = m.group(1) != null ? m.group(1) : m.group(2);
                String text = lit.replace("\\n", "\n").replace("\\t", "\t").replace("\\\"", "\"").replace("\\'", "'")
                    .replace("\\\\", "\\");
                if (!text.isEmpty()) out.add(text);
            }
        }
        return List.copyOf(out);
    }

    /** A copy of a JSON value that shares nothing with it: maps, lists and their elements. */
    static Object copy(Object v) {
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) out.put((String) e.getKey(), copy(e.getValue()));
            return out;
        }
        if (v instanceof List<?> l) {
            List<Object> out = new ArrayList<>();
            for (Object o : l) out.add(copy(o));
            return out;
        }
        return v;
    }

    // ------------------------------------------------------------------ mutation

    /** A small change of {@code v}, a value of type {@code t} within {@code schema}: one part of it, or all of it. */
    static Object mutate(Type t, Object v, Map<String, Object> schema, Seeded rnd, List<String> words) {
        return switch (t) {
            case Type.Prim p when p.kind() == PrimKind.BOOL -> !(v instanceof Boolean b && b);
            case Type.Prim p when p.kind().isFloat -> {
                BigDecimal d = v instanceof Number n ? new BigDecimal(n.toString()) : BigDecimal.ZERO;
                BigDecimal r = switch (rnd.nextInt(7)) {
                    case 0 -> d.add(BigDecimal.ONE);
                    case 1 -> d.subtract(BigDecimal.ONE);
                    case 2 -> d.multiply(BigDecimal.TWO);
                    case 3 -> d.divide(BigDecimal.TWO);
                    case 4 -> d.negate();
                    case 5 -> BigDecimal.ZERO;
                    default -> BigDecimal.valueOf(rnd.nextInt(2001) - 1000).movePointLeft(rnd.nextInt(4));
                };
                yield withinFloat(r, schema, d);
            }
            case Type.Prim p -> {
                BigInteger lo = integer(schema.get("minimum"), p.kind().min());
                BigInteger hi = integer(schema.get("maximum"), p.kind().max());
                BigInteger i = v instanceof BigInteger b ? b : v instanceof Number n ? BigInteger.valueOf(n.longValue()) : BigInteger.ZERO;
                BigInteger r = switch (rnd.nextInt(9)) {
                    case 0 -> i.add(BigInteger.ONE);
                    case 1 -> i.subtract(BigInteger.ONE);
                    case 2 -> i.shiftLeft(1);
                    case 3 -> i.shiftRight(1);
                    case 4 -> i.negate();
                    case 5 -> lo;
                    case 6 -> hi;
                    case 7 -> i.add(BigInteger.valueOf(rnd.nextInt(201) - 100));
                    default -> BigInteger.valueOf(rnd.nextLong(-1_000_000, 1_000_000));
                };
                yield r.max(lo).min(hi);
            }
            case Type.Str s -> {
                int max = Math.min(s.cap(), intOf(schema.get("maxLength"), s.cap()));
                int min = intOf(schema.get("minLength"), 0);
                yield mutateText(v instanceof String str ? str : "", min, max, rnd, words);
            }
            case Type.ListT l -> {
                yield mutateList(l.elem(), v, items(schema, l.elem()), intOf(schema.get("minItems"), 0),
                    Math.min(l.cap(), intOf(schema.get("maxItems"), l.cap())), rnd, words);
            }
            case Type.DequeT d -> {
                yield mutateList(d.elem(), v, items(schema, d.elem()), intOf(schema.get("minItems"), 0),
                    Math.min(d.cap(), intOf(schema.get("maxItems"), d.cap())), rnd, words);
            }
            case Type.SetT st -> mutateList(st.elem(), v, JsonValues.schema(st.elem()), 0, st.cap(), rnd, words);
            case Type.ArrayT a -> mutateList(a.elem(), v, items(schema, a.elem()), a.len(), a.len(), rnd, words);
            case Type.StructT st -> {
                if (!(v instanceof Map<?, ?>) || st.decl().fields.isEmpty()) yield v;
                @SuppressWarnings("unchecked")
                Map<String, Object> m = (Map<String, Object>) copy(v);
                Field f = st.decl().fields.get(rnd.nextInt(st.decl().fields.size()));
                Map<String, Object> props = map(schema.get("properties"));
                Map<String, Object> fs = props.containsKey(f.name) ? map(props.get(f.name)) : JsonValues.schema(f.type);
                m.put(f.name, mutate(f.type, m.containsKey(f.name) ? m.get(f.name) : first(f.type, fs), fs, rnd, words));
                yield m;
            }
            case Type.TupleT tt -> {
                if (!(v instanceof List<?>)) yield v;
                @SuppressWarnings("unchecked")
                List<Object> l = (List<Object>) copy(v);
                int i = rnd.nextInt(tt.elems().size());
                Type et = tt.elems().get(i);
                l.set(i, mutate(et, l.get(i), JsonValues.schema(et), rnd, words));
                yield l;
            }
            case Type.MapT mt -> {
                // As a list of entries: a key added or removed, or one value changed.
                List<Object> keys = Fuzz.values(mt.key(), JsonValues.schema(mt.key()));
                if (v instanceof Map<?, ?> m) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> out = (Map<String, Object>) copy(m);
                    int op = rnd.nextInt(3);
                    if (op == 0 && out.size() < mt.cap() && !keys.isEmpty()) {
                        Object k = mutate(mt.key(), keys.get(rnd.nextInt(keys.size())), JsonValues.schema(mt.key()), rnd, words);
                        out.put(String.valueOf(k), first(mt.value(), JsonValues.schema(mt.value())));
                    } else if (op == 1 && !out.isEmpty()) {
                        out.remove(new ArrayList<>(out.keySet()).get(rnd.nextInt(out.size())));
                    } else if (!out.isEmpty()) {
                        String k = new ArrayList<>(out.keySet()).get(rnd.nextInt(out.size()));
                        out.put(k, mutate(mt.value(), out.get(k), JsonValues.schema(mt.value()), rnd, words));
                    }
                    yield out;
                }
                yield v;
            }
            default -> {
                // An enum, an Option: another of the values of its type.
                List<Object> vs = Fuzz.values(t, schema);
                yield vs.isEmpty() ? v : copy(vs.get(rnd.nextInt(vs.size())));
            }
        };
    }

    /** A text with a piece inserted, a run deleted, doubled or cut off, or a byte replaced, within min to max bytes. */
    private static String mutateText(String s, int min, int max, Seeded rnd, List<String> words) {
        StringBuilder sb = new StringBuilder(s);
        int n = s.length();
        switch (rnd.nextInt(6)) {
            case 0, 1 -> {
                // Mostly the program's own literals: the markers its code looks for.
                String piece = !words.isEmpty() && rnd.nextInt(3) > 0 ? words.get(rnd.nextInt(words.size()))
                    : PIECES[rnd.nextInt(PIECES.length)];
                // Half the time at the start of a line, where a line-based format looks for its markers.
                int at = rnd.nextInt(n + 1);
                if (rnd.nextBoolean()) {
                    int nl = s.lastIndexOf('\n', Math.max(0, at - 1));
                    at = at == 0 || nl < 0 ? 0 : nl + 1;
                }
                sb.insert(at, piece);
            }
            case 2 -> {
                if (n > 0) {
                    int from = rnd.nextInt(n);
                    sb.delete(from, Math.min(n, from + 1 + rnd.nextInt(Math.max(1, n / 4))));
                }
            }
            case 3 -> {
                if (n > 0) {
                    int from = rnd.nextInt(n);
                    int to = Math.min(n, from + 1 + rnd.nextInt(Math.max(1, n / 2)));
                    sb.insert(to, s, from, to);
                }
            }
            case 4 -> {
                if (n > 0) sb.setCharAt(rnd.nextInt(n), PIECES[rnd.nextInt(PIECES.length)].charAt(0));
            }
            default -> sb.setLength(n == 0 ? 0 : rnd.nextInt(n));
        }
        String out = sb.toString();
        // Whole characters only: a cut may split a pair of surrogates. Cut from the end until it fits, the length of
        // each prefix known from one pass, not by encoding the text again at each cut: a long text would take
        // quadratic time.
        int[] lens = utf8Lengths(out);
        int k = out.length();
        while (lens[k] > max) k = Character.isLowSurrogate(out.charAt(k - 1)) && k > 1 ? k - 2 : k - 1;
        if (k > 0 && Character.isHighSurrogate(out.charAt(k - 1))) k--;
        out = out.substring(0, k);
        // The text no longer ends in a high surrogate that an "a" could pair with, so each "a" adds one byte.
        int need = min - lens[k];
        return need > 0 ? out + "a".repeat(need) : out;
    }

    /**
     * The UTF-8 length of each prefix of s, as {@link String#getBytes} encodes it: element k is that of the first k
     * chars. A pair of surrogates is 4 bytes, and a surrogate that is not in a pair, one: the '?' it is replaced by.
     */
    private static int[] utf8Lengths(String s) {
        int n = s.length();
        int[] lens = new int[n + 1];
        int total = 0;
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            if (Character.isHighSurrogate(c) && i + 1 < n && Character.isLowSurrogate(s.charAt(i + 1))) {
                // The prefix that ends between the two holds the high surrogate alone.
                lens[i + 1] = total + 1;
                total += 4;
                lens[i + 2] = total;
                i++;
                continue;
            }
            total += c < 0x80 ? 1 : c < 0x800 ? 2 : Character.isSurrogate(c) ? 1 : 3;
            lens[i + 1] = total;
        }
        return lens;
    }

    private static Object mutateList(Type elem, Object v, Map<String, Object> items, int min, int max, Seeded rnd,
                                     List<String> words) {
        List<Object> l = v instanceof List<?> list ? new ArrayList<>(list) : new ArrayList<>();
        int op = min == max ? 2 : rnd.nextInt(4);
        if (op == 0 && l.size() < max) {
            Object e = l.isEmpty() || rnd.nextBoolean() ? first(elem, items) : copy(l.get(rnd.nextInt(l.size())));
            l.add(rnd.nextInt(l.size() + 1), mutate(elem, e, items, rnd, words));
        } else if (op == 1 && l.size() > min) {
            l.remove(rnd.nextInt(l.size()));
        } else if (op == 3 && !l.isEmpty() && l.size() < max) {
            l.add(copy(l.get(rnd.nextInt(l.size()))));
        } else if (!l.isEmpty()) {
            int i = rnd.nextInt(l.size());
            l.set(i, mutate(elem, l.get(i), items, rnd, words));
        }
        return l;
    }

    // ------------------------------------------------------------------ shrinking

    /**
     * The smallest value of type {@code t} found, starting from {@code v}, that {@code fails} still holds for: parts
     * removed, texts cut, numbers moved toward zero. Each candidate costs a call; {@code budget} counts them down.
     */
    static Object shrink(Type t, Object v, Map<String, Object> schema, Predicate<Object> fails, int[] budget) {
        return switch (t) {
            case Type.Str s when v instanceof String str -> {
                int min = intOf(schema.get("minLength"), 0);
                yield shrinkText(str, min, fails, budget);
            }
            case Type.ListT l when v instanceof List<?> list -> shrinkList(l.elem(), list, items(schema, l.elem()),
                intOf(schema.get("minItems"), 0), fails, budget);
            case Type.DequeT d when v instanceof List<?> list -> shrinkList(d.elem(), list, items(schema, d.elem()),
                intOf(schema.get("minItems"), 0), fails, budget);
            case Type.SetT st when v instanceof List<?> list -> shrinkList(st.elem(), list, JsonValues.schema(st.elem()), 0, fails, budget);
            case Type.ArrayT a when v instanceof List<?> list -> shrinkList(a.elem(), list, items(schema, a.elem()), a.len(), fails, budget);
            case Type.Prim p when p.kind().isInt() && v instanceof BigInteger i -> {
                BigInteger lo = integer(schema.get("minimum"), p.kind().min());
                BigInteger hi = integer(schema.get("maximum"), p.kind().max());
                BigInteger target = BigInteger.ZERO.max(lo).min(hi);
                BigInteger cur = i;
                // Halve the distance to the plainest number while the call still fails at the same place.
                while (!cur.equals(target) && budget[0] > 0) {
                    BigInteger next = null;
                    for (BigInteger c : new BigInteger[] {target, cur.add(target).shiftRight(1),
                        cur.compareTo(target) > 0 ? cur.subtract(BigInteger.ONE) : cur.add(BigInteger.ONE)}) {
                        if (c.equals(cur) || budget[0]-- <= 0) continue;
                        if (fails.test(c)) {
                            next = c;
                            break;
                        }
                    }
                    if (next == null) break;
                    cur = next;
                }
                yield cur;
            }
            case Type.StructT st when v instanceof Map<?, ?> m -> {
                @SuppressWarnings("unchecked")
                Map<String, Object> cur = (Map<String, Object>) copy(m);
                Map<String, Object> props = map(schema.get("properties"));
                for (Field f : st.decl().fields) {
                    if (!cur.containsKey(f.name)) continue;
                    Map<String, Object> fs = props.containsKey(f.name) ? map(props.get(f.name)) : JsonValues.schema(f.type);
                    Map<String, Object> base = cur;
                    Object best = shrink(f.type, cur.get(f.name), fs, x -> {
                        Map<String, Object> c = new LinkedHashMap<>(base);
                        c.put(f.name, x);
                        return fails.test(c);
                    }, budget);
                    cur = new LinkedHashMap<>(cur);
                    cur.put(f.name, best);
                }
                yield cur;
            }
            case Type.TupleT tt when v instanceof List<?> l -> {
                List<Object> cur = new ArrayList<>(l);
                for (int i = 0; i < tt.elems().size() && i < cur.size(); i++) {
                    cur = shrinkAt(cur, i, tt.elems().get(i), JsonValues.schema(tt.elems().get(i)), fails, budget);
                }
                yield cur;
            }
            default -> v;
        };
    }

    /** A text with runs taken out, halves first, then quarters, down to single characters, while it still fails. */
    private static String shrinkText(String s, int min, Predicate<Object> fails, int[] budget) {
        String cur = s;
        if (min == 0 && !cur.isEmpty() && budget[0]-- > 0 && fails.test("")) return "";
        for (int chunk = Math.max(1, cur.length() / 2); chunk >= 1 && budget[0] > 0; chunk /= 2) {
            boolean removed = true;
            while (removed && budget[0] > 0) {
                removed = false;
                for (int from = 0; from < cur.length() && budget[0] > 0; ) {
                    int to = Math.min(cur.length(), from + chunk);
                    String c = cur.substring(0, from) + cur.substring(to);
                    // Whole characters: a run must not start or end inside a pair of surrogates.
                    boolean whole = (from == 0 || !Character.isLowSurrogate(cur.charAt(from)))
                        && (to == cur.length() || !Character.isLowSurrogate(cur.charAt(to)));
                    if (whole && utf8Length(c) >= min && budget[0]-- > 0 && fails.test(c)) {
                        cur = c;
                        removed = true;
                    } else {
                        from += chunk;
                    }
                }
            }
            if (chunk == 1) break;
        }
        return cur;
    }

    /** A list with elements taken out (runs, then one at a time), then each element shrunk, while it still fails. */
    private static List<Object> shrinkList(Type elem, List<?> l, Map<String, Object> items, int min, Predicate<Object> fails,
                                           int[] budget) {
        List<Object> cur = new ArrayList<>(l);
        for (int chunk = Math.max(1, cur.size() / 2); chunk >= 1 && budget[0] > 0; chunk /= 2) {
            for (int from = 0; from < cur.size() && cur.size() - chunk >= min && budget[0] > 0; ) {
                List<Object> c = new ArrayList<>(cur.subList(0, from));
                c.addAll(cur.subList(Math.min(cur.size(), from + chunk), cur.size()));
                if (budget[0]-- > 0 && fails.test(c)) {
                    cur = c;
                } else {
                    from += chunk;
                }
            }
            if (chunk == 1) break;
        }
        for (int i = 0; i < cur.size() && budget[0] > 0; i++) cur = shrinkAt(cur, i, elem, items, fails, budget);
        return cur;
    }

    /** A copy of cur with its element i, of type t and schema, shrunk while the whole still fails. */
    private static List<Object> shrinkAt(List<Object> cur, int i, Type t, Map<String, Object> schema, Predicate<Object> fails,
                                         int[] budget) {
        Object best = shrink(t, cur.get(i), schema, x -> {
            List<Object> c = new ArrayList<>(cur);
            c.set(i, x);
            return fails.test(c);
        }, budget);
        List<Object> out = new ArrayList<>(cur);
        out.set(i, best);
        return out;
    }

    // ------------------------------------------------------------------ helpers

    private static Object first(Type t, Map<String, Object> schema) {
        List<Object> vs = Fuzz.values(t, schema);
        return vs.isEmpty() ? null : copy(vs.get(0));
    }

    private static Map<String, Object> items(Map<String, Object> schema, Type elem) {
        Object i = schema.get("items");
        return i instanceof Map<?, ?> ? map(i) : JsonValues.schema(elem);
    }

    private static BigDecimal withinFloat(BigDecimal r, Map<String, Object> schema, BigDecimal otherwise) {
        BigDecimal lo = schema.get("minimum") != null ? new BigDecimal(schema.get("minimum").toString()) : null;
        BigDecimal hi = schema.get("maximum") != null ? new BigDecimal(schema.get("maximum").toString()) : null;
        if (lo != null && r.compareTo(lo) < 0) return lo;
        if (hi != null && r.compareTo(hi) > 0) return hi;
        if (schema.get("exclusiveMinimum") != null && r.compareTo(new BigDecimal(schema.get("exclusiveMinimum").toString())) <= 0) {
            return otherwise;
        }
        if (schema.get("exclusiveMaximum") != null && r.compareTo(new BigDecimal(schema.get("exclusiveMaximum").toString())) >= 0) {
            return otherwise;
        }
        return r;
    }

    private static int utf8Length(String s) {
        return s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    }
}
