package alang.interp;

import alang.ast.Ast;
import alang.ast.Ast.*;
import alang.interp.Values.*;
import alang.types.*;
import alang.util.*;
import java.math.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Mapping between ALang values and JSON, used by tool calls.
 * <ul>
 *   <li>bool, integers, floats map to JSON booleans and numbers</li>
 *   <li>str[N] maps to a string of at most N UTF-8 bytes</li>
 *   <li>[T; N] and list[T; N] map to arrays (exactly N / at most N items)</li>
 *   <li>structs map to objects with every field present</li>
 *   <li>enum variants without payload map to "Variant"; with payload to {"Variant": [values...]}</li>
 *   <li>Option&lt;T&gt; maps to null for Option.None and to T's own JSON for Option.Some(x), so a struct field or
 *       tool parameter of that type may also be left out; an Option of an Option keeps the variant form, as null
 *       could then be either</li>
 *   <li>Secret&lt;T&gt; maps to T's own JSON, both ways; where a value is shown rather than used, as in a recorded host
 *       call, each secret is {@link #REDACTED} instead ({@link #redacted})</li>
 * </ul>
 */
public final class JsonValues {
    private JsonValues() {}

    /** What a recorded host call shows in place of a secret: {"secret": "redacted"}. */
    public static final Map<String, Object> REDACTED = Collections.unmodifiableMap(Json.obj("secret", "redacted"));

    /** Whether {@code j} is the JSON a secret is recorded as. */
    public static boolean isRedacted(Object j) {
        return REDACTED.equals(j);
    }

    /** The type of the value in a Secret<T>: T. */
    private static Type secretValue(Type t) {
        return ((Type.StructT) t).decl().fields.get(0).type;
    }

    /**
     * {@code j}, the JSON of a value of type {@code t}, with each secret in it replaced by {@link #REDACTED}: what a
     * record of a host call shows, so that the secrets a program passes to its host, or gets from it, never reach the
     * caller that reads the record.
     */
    public static Object redacted(Object j, Type t) {
        if (!Type.holdsSecret(t)) return j;
        return switch (t) {
            case Type.StructT st when Type.isSecret(st) -> REDACTED;
            case Type.StructT st -> {
                Map<String, Object> out = new LinkedHashMap<>();
                for (Field f : st.decl().fields) out.put(f.name, redacted(((Map<?, ?>) j).get(f.name), f.type));
                yield out;
            }
            case Type.ArrayT a -> redactedItems(j, a.elem());
            case Type.ListT l -> redactedItems(j, l.elem());
            case Type.TupleT tt -> {
                List<Object> out = new ArrayList<>();
                List<?> items = (List<?>) j;
                for (int i = 0; i < items.size(); i++) out.add(redacted(items.get(i), tt.elems().get(i)));
                yield out;
            }
            case Type.MapT mt when mt.key() instanceof Type.Str -> {
                Map<String, Object> out = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : ((Map<?, ?>) j).entrySet()) out.put((String) e.getKey(), redacted(e.getValue(), mt.value()));
                yield out;
            }
            case Type.MapT mt -> {
                // A key cannot hold a secret (E0801): only the values can.
                List<Object> out = new ArrayList<>();
                for (Object pair : (List<?>) j) out.add(List.of(((List<?>) pair).get(0), redacted(((List<?>) pair).get(1), mt.value())));
                yield out;
            }
            case Type.EnumT et when nullable(et) != null -> j == null ? null : redacted(j, nullable(et));
            case Type.EnumT et -> {
                if (!(j instanceof Map<?, ?> m)) yield j;
                Map.Entry<?, ?> e = m.entrySet().iterator().next();
                Variant var = et.decl().variants.stream().filter(v -> v.name.equals(e.getKey())).findFirst().orElseThrow();
                List<Object> vals = new ArrayList<>();
                List<?> given = (List<?>) e.getValue();
                for (int i = 0; i < given.size(); i++) vals.add(redacted(given.get(i), var.payload.get(i)));
                yield Json.obj(var.name, vals);
            }
            default -> j;
        };
    }

    private static List<Object> redactedItems(Object j, Type elem) {
        List<Object> out = new ArrayList<>();
        for (Object x : (List<?>) j) out.add(redacted(x, elem));
        return out;
    }

    /**
     * The value of type {@code t} that holds nothing: 0, false, 0.0, empty strs and collections, arrays and structs of such
     * values, and the first variant of an enum. A replayed host call answers a secret, which its record does not hold,
     * with it.
     */
    static Object zero(Type t) {
        return switch (t) {
            case Type.Prim p -> p.kind() == PrimKind.BOOL ? (Object) false : p.kind().isFloat ? (Object) 0.0
                : p.kind().wide() ? (Object) BigInteger.ZERO : (Object) 0L;
            case Type.Str st -> new StrV(new byte[st.cap()], 0);
            case Type.ListT l -> new ListV(new Object[l.cap()], 0);
            case Type.SetT st -> new ListV(new Object[st.cap()], 0);
            case Type.DequeT d -> new DequeV(new Object[d.cap()], 0, 0);
            case Type.MapT m -> new MapV(new Object[m.cap()], new Object[m.cap()], 0);
            case Type.ArrayT a -> {
                Object[] items = new Object[a.len()];
                for (int i = 0; i < items.length; i++) items[i] = zero(a.elem());
                yield new ArrV(items);
            }
            case Type.TupleT tt -> new StructV(tt.elems().stream().map(JsonValues::zero).toArray());
            case Type.StructT st -> new StructV(st.decl().fields.stream().map(f -> zero(f.type)).toArray());
            case Type.EnumT et -> new EnumV(0, et.decl().variants.get(0).payload.stream().map(JsonValues::zero).toArray());
            default -> null;
        };
    }

    public static final class DecodeException extends RuntimeException {
        public DecodeException(String message) {
            super(message);
        }
    }

    /** A result that JSON cannot represent: NaN, an infinity, or a str that is not UTF-8 text. */
    public static final class EncodeException extends RuntimeException {
        /** Where the value is, relative to the one being encoded: "", ".items[2]". */
        private final String path;
        private final String problem;

        EncodeException(String path, String problem) {
            super(path + ": " + problem);
            this.path = path;
            this.problem = problem;
        }

        /** The same problem, one level further out: inside {@code segment}. */
        EncodeException within(String segment) {
            return new EncodeException(segment + path, problem);
        }

        /** Where the value is, relative to the one being encoded: "", ".items[2]". */
        public String path() {
            return path;
        }

        /** The message, with the path starting at {@code root}: "result.items[2]: ...". */
        public String messageAt(String root) {
            return root + path + ": " + problem;
        }
    }

    // ------------------------------------------------------------------ Option

    /** Whether t is the built-in Option&lt;T&gt; (an instance of it). */
    public static boolean isOption(Type t) {
        if (!(t instanceof Type.EnumT et)) return false;
        Item origin = Ast.origin(et.decl());
        return origin.builtin && origin instanceof EnumDecl d && d.name.equals("Option");
    }

    /**
     * The T of an Option&lt;T&gt; whose JSON is null or T's JSON, or null for any other type. An Option of an Option
     * keeps the variant form ("None", {"Some": [...]}): null would stand for both Option.None and
     * Option.Some(Option.None). Option.None is variant 0, Option.Some variant 1.
     */
    public static Type nullable(Type t) {
        if (!isOption(t)) return null;
        Type inner = ((Type.EnumT) t).decl().variants.get(1).payload.get(0);
        return isOption(inner) ? null : inner;
    }

    /**
     * Whether a struct field or tool parameter of type t may be left out of an object, as Option.None: any Option,
     * an Option of an Option too, as leaving it out can only mean the outer Option.None.
     */
    public static boolean omittable(Type t) {
        return isOption(t);
    }

    /** Option.None, the value a nullable Option left out of an object or given as null takes. */
    public static Object none() {
        return new EnumV(0, new Object[0]);
    }

    // ------------------------------------------------------------------ schema

    /**
     * The JSON Schema of a type's JSON form. The `///` doc comments of structs, enums, fields and variants
     * become descriptions; every call returns new maps, which the caller may change.
     */
    /** The largest f32, as it prints: every number up to it reads as a finite f32. */
    static final BigDecimal F32_LIMIT = new BigDecimal(Float.toString(Float.MAX_VALUE));

    public static Map<String, Object> schema(Type t) {
        return switch (t) {
            case Type.Prim p -> {
                PrimKind k = p.kind();
                if (k == PrimKind.BOOL) yield Json.obj("type", "boolean");
                // An f32 reads any number up to its largest, 3.4028235e38 as it prints, and refuses one beyond, which would
                // round to an infinity: the schema says so, as it gives each integer type its range.
                if (k == PrimKind.F32) yield Json.obj("type", "number", "minimum", F32_LIMIT.negate(), "maximum", F32_LIMIT);
                if (k.isFloat) yield Json.obj("type", "number");
                yield Json.obj("type", "integer", "minimum", k.min(), "maximum", k.max());
            }
            case Type.Str s -> Json.obj("type", "string", "maxLength", s.cap(),
                "description", "UTF-8 text of at most " + s.cap() + " bytes");
            case Type.ArrayT a -> Json.obj("type", "array", "items", schema(a.elem()), "minItems", a.len(), "maxItems", a.len());
            case Type.ListT l -> Json.obj("type", "array", "items", schema(l.elem()), "maxItems", l.cap());
            case Type.DequeT d -> Json.obj("type", "array", "items", schema(d.elem()), "maxItems", d.cap());
            case Type.StructT st when Type.isSecret(st) -> {
                // A secret the caller sends: never written back, which writeOnly says.
                Map<String, Object> inner = new LinkedHashMap<>(schema(secretValue(st)));
                inner.put("writeOnly", true);
                String was = inner.get("description") instanceof String d ? d + "; " : "";
                inner.put("description", was + "a secret: the tool uses it, but never shows or returns it");
                yield inner;
            }
            case Type.StructT st -> {
                Map<String, Object> props = new LinkedHashMap<>();
                List<Object> required = new ArrayList<>();
                for (Field f : st.decl().fields) {
                    Map<String, Object> fs = new LinkedHashMap<>(describe(schema(f.type), f.doc));
                    if (f.defConst == null || f.defConst.value == null) {
                        // An Option that is left out is Option.None.
                        if (!omittable(f.type)) required.add(f.name);
                    } else if (!Type.holdsSecret(f.type)) {
                        // Optional: an object that leaves it out gets the default. One JSON cannot write is not
                        // shown, nor one that holds a secret, which the schema would show the calling model.
                        try {
                            fs.put("default", toJson(f.defConst.value, f.type));
                        } catch (EncodeException notJson) {
                            // left out
                        }
                    }
                    props.put(f.name, fs);
                }
                yield describe(Json.obj("type", "object", "properties", props, "required", required,
                    "additionalProperties", false), st.decl().doc);
            }
            case Type.SetT st -> Json.obj("type", "array", "items", schema(st.elem()), "maxItems", st.cap(), "uniqueItems", true);
            case Type.MapT mt when mt.key() instanceof Type.Str ks -> Json.obj("type", "object", "additionalProperties",
                schema(mt.value()), "propertyNames", Json.obj("maxLength", ks.cap()), "maxProperties", mt.cap());
            case Type.MapT mt -> Json.obj("type", "array", "items", schema(new Type.TupleT(List.of(mt.key(), mt.value()))),
                "maxItems", mt.cap(), "description", "[key, value] pairs, each key once");
            case Type.TupleT tt -> {
                List<Object> items = new ArrayList<>();
                for (Type e : tt.elems()) items.add(schema(e));
                yield Json.obj("type", "array", "prefixItems", items, "items", false, "minItems", items.size(),
                    "maxItems", items.size());
            }
            case Type.EnumT et when nullable(et) != null -> {
                Map<String, Object> inner = schema(nullable(et));
                yield Json.obj("anyOf", List.of(inner, Json.obj("type", "null")),
                    "description", "null when there is none");
            }
            case Type.EnumT et -> describe(enumSchema(et.decl()), et.decl().doc);
            default -> Json.obj();
        };
    }

    /**
     * {@code schema} with {@code doc} in front of its description: a field's or parameter's own doc comes
     * first, then what its type says, such as the doc of a struct or the byte limit of a str.
     */
    public static Map<String, Object> describe(Map<String, Object> schema, String doc) {
        if (doc.isEmpty()) return schema;
        Object own = schema.get("description");
        schema.put("description", own == null ? doc : doc + "\n" + own);
        return schema;
    }

    /**
     * Variants without a payload are one string enum, unless one of them is documented: an enum cannot
     * describe its values one by one, so then each becomes a {"const": name} alternative of its own.
     */
    private static Map<String, Object> enumSchema(EnumDecl d) {
        boolean documentedUnit = d.variants.stream().anyMatch(v -> v.payload.isEmpty() && !v.doc.isEmpty());
        List<Object> units = new ArrayList<>();
        List<Object> alternatives = new ArrayList<>();
        for (Variant v : d.variants) {
            if (v.payload.isEmpty()) {
                if (documentedUnit) {
                    alternatives.add(describe(Json.obj("type", "string", "const", v.name), v.doc));
                } else {
                    units.add(v.name);
                }
            } else {
                List<Object> items = new ArrayList<>();
                for (Type t : v.payload) items.add(schema(t));
                Map<String, Object> arr = Json.obj("type", "array", "prefixItems", items,
                    "minItems", items.size(), "maxItems", items.size());
                alternatives.add(describe(Json.obj("type", "object", "properties", Json.obj(v.name, arr),
                    "required", List.of(v.name), "additionalProperties", false), v.doc));
            }
        }
        if (alternatives.isEmpty()) return Json.obj("type", "string", "enum", units);
        if (!units.isEmpty()) alternatives.add(0, Json.obj("type", "string", "enum", units));
        return Json.obj("oneOf", alternatives);
    }

    // ------------------------------------------------------------------ encode

    /**
     * The JSON form of a value.
     *
     * @throws EncodeException for NaN, infinities and str values that are not UTF-8, which JSON cannot
     *     represent: writing null or U+FFFD instead, as before, made a broken result look like a successful
     *     one
     */
    public static Object toJson(Object v, Type t) {
        return switch (t) {
            case Type.Prim p -> {
                PrimKind k = p.kind();
                if (k == PrimKind.BOOL) yield v;
                if (k.isFloat) {
                    double d = (Double) v;
                    if (!Double.isFinite(d)) {
                        throw new EncodeException("", "the " + k.name + " value " + Format.toText(v, t)
                            + " has no JSON representation; JSON has no NaN or infinity, so check for them in the tool "
                            + "and return an enum instead");
                    }
                    // BigDecimal has no negative zero, so a zero stays a double, which Json writes as -0.0 or 0.0.
                    if (d == 0) yield d;
                    // The shortest decimal that reads back as the same f32, as print shows it: 0.1, not
                    // the 0.10000000149011612 that the widened double would print.
                    BigDecimal shortest = new BigDecimal(k == PrimKind.F32 ? Float.toString((float) d) : Double.toString(d));
                    // A scale of 0 prints as an integer: 123456789.0 ("1.23456789E8") came back as 123456789,
                    // which JSON readers such as Python's turn into an int, while 1234567.0 stayed a float.
                    yield shortest.scale() == 0 ? shortest.setScale(1) : shortest;
                }
                yield IntOps.big(k, v);
            }
            case Type.Str s -> {
                StrV sv = (StrV) v;
                yield utf8Text(sv);
            }
            case Type.ArrayT a -> elements(((ArrV) v).items, ((ArrV) v).items.length, a.elem());
            case Type.ListT l -> elements(((ListV) v).items, ((ListV) v).len, l.elem());
            case Type.DequeT d -> elements(((DequeV) v).asList().items, ((DequeV) v).len, d.elem());
            case Type.StructT st when Type.isSecret(st) -> toJson(((StructV) v).fields[0], secretValue(st));
            case Type.StructT st -> {
                Map<String, Object> out = new LinkedHashMap<>();
                int i = 0;
                for (Field f : st.decl().fields) {
                    try {
                        out.put(f.name, toJson(((StructV) v).fields[i++], f.type));
                    } catch (EncodeException e) {
                        throw e.within("." + f.name);
                    }
                }
                yield out;
            }
            case Type.TupleT tt -> {
                List<Object> out = new ArrayList<>();
                for (int i = 0; i < tt.elems().size(); i++) out.add(element(((StructV) v).fields[i], tt.elems().get(i), i));
                yield out;
            }
            case Type.SetT st -> elements(((ListV) v).items, ((ListV) v).len, st.elem());
            case Type.MapT mt -> {
                MapV mv = (MapV) v;
                if (mt.key() instanceof Type.Str) {
                    Map<String, Object> out = new LinkedHashMap<>();
                    for (int i = 0; i < mv.len; i++) {
                        String key = (String) toJson(mv.keys[i], mt.key());
                        try {
                            out.put(key, toJson(mv.vals[i], mt.value()));
                        } catch (EncodeException e) {
                            throw e.within("." + key);
                        }
                    }
                    yield out;
                }
                List<Object> out = new ArrayList<>();
                for (int i = 0; i < mv.len; i++) out.add(List.of(element(mv.keys[i], mt.key(), i), element(mv.vals[i], mt.value(), i)));
                yield out;
            }
            case Type.EnumT et when nullable(et) != null -> {
                EnumV ev = (EnumV) v;
                yield ev.tag == 0 ? null : toJson(ev.payload[0], nullable(et));
            }
            case Type.EnumT et -> {
                EnumV ev = (EnumV) v;
                Variant var = et.decl().variants.get(ev.tag);
                if (var.payload.isEmpty()) yield var.name;
                List<Object> vals = new ArrayList<>();
                for (int i = 0; i < var.payload.size(); i++) {
                    try {
                        vals.add(toJson(ev.payload[i], var.payload.get(i)));
                    } catch (EncodeException e) {
                        throw e.within("." + var.name + "[" + i + "]");
                    }
                }
                yield Json.obj(var.name, vals);
            }
            default -> null;
        };
    }

    /**
     * The text of a str for a JSON string, which can only hold Unicode text. Decoding leniently, as before,
     * turned each byte that is not UTF-8 into U+FFFD, so different results came back as the same string.
     */
    private static String utf8Text(StrV sv) {
        String text = Utf8.decode(sv.b, sv.len);
        if (text == null) {
            int at = Utf8.firstBad(sv.b, sv.len);
            throw new EncodeException("", "the str value is not UTF-8 text (byte 0x"
                + String.format(java.util.Locale.ROOT, "%02x", sv.b[at] & 0xFF) + " at offset " + at
                + "), so it has no JSON string; return its bytes as a list[u8; N] instead");
        }
        return text;
    }

    /** An element of an array or list; its path is built only for an error. */
    private static List<Object> elements(Object[] items, int n, Type t) {
        List<Object> out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add(element(items[i], t, i));
        return out;
    }

    private static Object element(Object v, Type t, int i) {
        try {
            return toJson(v, t);
        } catch (EncodeException e) {
            throw e.within("[" + i + "]");
        }
    }

    // ------------------------------------------------------------------ decode

    /**
     * The value of type t that JSON text stands for, the first {@code len} bytes of {@code b}, or null if it is not
     * UTF-8 JSON of that type: from_json, and the input of a fn main(input: T). The C prelude's al_json functions
     * accept the same text and give the same values.
     */
    public static Object decodeText(byte[] b, int len, Type t) {
        return decodeText(b, len, t, new Meter(0));
    }

    /**
     * As above, for from_json, charging {@code cost} what reading the text takes ({@link #readCost}) before it is read:
     * a text that fails late costs what reading it took, and an exhausted budget stops the run first.
     */
    static Object decodeText(byte[] b, int len, Type t, Meter cost) {
        cost.units(readCost(b, len));
        String text = Utf8.decode(b, len);
        if (text == null) return null;
        try {
            return fromJson(Json.parse(text), t, "");
        } catch (Json.ParseException | DecodeException e) {
            return null;
        }
    }

    /**
     * What reading JSON text costs, besides its bytes, judged from the bytes alone, valid JSON or not: {@link
     * Meter#JSON_READ} for each value, which is one and one more for each '[', '{', ',' and ':' outside its strings
     * (exact for valid text, but for an empty array or object, counted once more), and {@link Meter#JSON_DIGIT} for each
     * digit outside its strings and for each power of ten, to 400, that an exponent such as e-300 moves the point.
     */
    static long readCost(byte[] b, int len) {
        long units = Meter.JSON_READ;
        boolean inString = false;
        for (int i = 0; i < len; i++) {
            byte c = b[i];
            if (inString) {
                if (c == '\\') i++;
                else if (c == '"') inString = false;
            } else if (c == '"') {
                inString = true;
            } else if (c == '[' || c == '{' || c == ',' || c == ':') {
                units += Meter.JSON_READ;
            } else if (c >= '0' && c <= '9') {
                units += Meter.JSON_DIGIT;
            } else if ((c == 'e' || c == 'E') && i > 0 && (b[i - 1] >= '0' && b[i - 1] <= '9' || b[i - 1] == '.')) {
                int j = i + 1;
                if (j < len && (b[j] == '+' || b[j] == '-')) j++;
                long exp = 0;
                for (; j < len && b[j] >= '0' && b[j] <= '9'; j++) exp = Math.min(400, exp * 10 + (b[j] - '0'));
                units += Meter.JSON_DIGIT * exp;
            }
        }
        return units;
    }

    public static Object fromJson(Object j, Type t, String path) {
        return switch (t) {
            case Type.Prim p -> {
                PrimKind k = p.kind();
                if (k == PrimKind.BOOL) {
                    if (j instanceof Boolean b) yield b;
                    throw fail(path, "expected a boolean");
                }
                if (k.isFloat) {
                    // Round once, straight to the target type: f32 via f64 would round twice.
                    boolean f32 = k == PrimKind.F32;
                    double d;
                    // Json.parse returns a Double only for a negative zero such as -0.0.
                    if (j instanceof Double negativeZero) d = negativeZero;
                    else if (j instanceof BigInteger bi) d = f32 ? bi.floatValue() : bi.doubleValue();
                    // Through its text: correctly rounded as BigDecimal's own conversion is, which takes microseconds for
                    // a number far from 1, such as 1e-300.
                    else if (j instanceof BigDecimal bd) d = f32 ? Float.parseFloat(bd.toString()) : Double.parseDouble(bd.toString());
                    else throw fail(path, "expected a number");
                    // Too large a number rounds to an infinity, which is not the number that was sent.
                    if (Double.isInfinite(d)) throw fail(path, j + " is out of range for " + k.name);
                    yield d;
                }
                BigInteger v;
                if (j instanceof Double) {
                    // A negative zero such as -0.0: as an integer, simply 0.
                    v = BigInteger.ZERO;
                } else if (j instanceof BigInteger bi) {
                    v = bi;
                } else if (j instanceof BigDecimal bd) {
                    // Decide from the digit count first: converting a number such as 1e100000000 or
                    // 1e-100000000 exactly would take minutes for a value no integer type can hold.
                    long intDigits = (long) bd.precision() - bd.scale();
                    if (bd.signum() == 0) {
                        v = BigInteger.ZERO;
                    } else if (intDigits > (k.wide() ? 40 : 20)) {
                        throw fail(path, bd + " is out of range for " + k.name + " (" + k.min() + ".." + k.max() + ")");
                    } else if (intDigits <= 0) {
                        throw fail(path, "expected an integer, found " + bd);
                    } else {
                        try {
                            v = bd.toBigIntegerExact();
                        } catch (ArithmeticException e) {
                            throw fail(path, "expected an integer, found " + bd);
                        }
                    }
                } else {
                    throw fail(path, "expected an integer");
                }
                if (!k.fits(v)) throw fail(path, v + " is out of range for " + k.name + " (" + k.min() + ".." + k.max() + ")");
                yield IntOps.of(k, v);
            }
            case Type.Str s -> {
                if (!(j instanceof String str)) throw fail(path, "expected a string");
                byte[] b = str.getBytes(StandardCharsets.UTF_8);
                if (b.length > s.cap()) throw fail(path, "string is " + b.length + " bytes, capacity is " + s.cap());
                byte[] buf = new byte[s.cap()];
                System.arraycopy(b, 0, buf, 0, b.length);
                yield new StrV(buf, b.length);
            }
            case Type.ArrayT a -> {
                if (!(j instanceof List<?> l)) throw fail(path, "expected an array");
                if (l.size() != a.len()) throw fail(path, "expected exactly " + a.len() + " items, found " + l.size());
                Object[] items = new Object[a.len()];
                for (int i = 0; i < items.length; i++) items[i] = fromJson(l.get(i), a.elem(), path + "[" + i + "]");
                yield new ArrV(items);
            }
            case Type.ListT lt -> {
                if (!(j instanceof List<?> l)) throw fail(path, "expected an array");
                if (l.size() > lt.cap()) throw fail(path, "at most " + lt.cap() + " items allowed, found " + l.size());
                Object[] items = new Object[lt.cap()];
                for (int i = 0; i < l.size(); i++) items[i] = fromJson(l.get(i), lt.elem(), path + "[" + i + "]");
                yield new ListV(items, l.size());
            }
            case Type.DequeT dq -> DequeV.of((ListV) fromJson(j, new Type.ListT(dq.elem(), dq.cap()), path));
            case Type.StructT st when Type.isSecret(st) -> {
                // A recording holds no secret: a replay answers one with a value that holds nothing.
                if (isRedacted(j)) yield new StructV(new Object[] {zero(secretValue(st))});
                try {
                    yield new StructV(new Object[] {fromJson(j, secretValue(st), path)});
                } catch (DecodeException e) {
                    // Said without the value, which is secret.
                    throw fail(path, "not the JSON of " + secretValue(st) + " (the value is secret)");
                }
            }
            case Type.StructT st -> {
                if (!(j instanceof Map<?, ?> m)) throw fail(path, "expected an object");
                for (Object key : m.keySet()) if (st.decl().fieldIndex((String) key) < 0) throw fail(path, "unknown field \"" + key + "\"");
                Object[] fields = new Object[st.decl().fields.size()];
                int i = 0;
                for (Field f : st.decl().fields) {
                    if (!m.containsKey(f.name)) {
                        if (f.defConst != null && f.defConst.value != null) {
                            fields[i++] = Values.copy(f.defConst.value, new Meter(0));
                        } else if (omittable(f.type)) {
                            fields[i++] = none();
                        } else {
                            throw fail(path, "missing field \"" + f.name + "\"");
                        }
                        continue;
                    }
                    fields[i++] = fromJson(m.get(f.name), f.type, path + "." + f.name);
                }
                yield new StructV(fields);
            }
            case Type.SetT st -> {
                if (!(j instanceof List<?> l)) throw fail(path, "expected an array");
                if (l.size() > st.cap()) throw fail(path, "at most " + st.cap() + " items allowed, found " + l.size());
                ListV s = new ListV(new Object[st.cap()], 0);
                // Arguments are read before the call, and cost it nothing.
                Meter free = new Meter(0);
                for (int i = 0; i < l.size(); i++) {
                    Object x = fromJson(l.get(i), st.elem(), path + "[" + i + "]");
                    if (Stdlib.find(s.items, s.len, x, st.elem(), free) >= 0) throw fail(path + "[" + i + "]", "duplicate item");
                    Stdlib.setInsert(s, x, st.elem(), null, free);
                }
                yield s;
            }
            case Type.MapT mt -> {
                MapV m = new MapV(new Object[mt.cap()], new Object[mt.cap()], 0);
                List<Object[]> entries = new ArrayList<>();
                if (mt.key() instanceof Type.Str) {
                    if (!(j instanceof Map<?, ?> o)) throw fail(path, "expected an object");
                    for (Map.Entry<?, ?> e : o.entrySet()) entries.add(new Object[] {e.getKey(), e.getValue(), "." + e.getKey()});
                } else {
                    if (!(j instanceof List<?> l)) throw fail(path, "expected an array of [key, value] pairs");
                    for (int i = 0; i < l.size(); i++) {
                        if (!(l.get(i) instanceof List<?> pair) || pair.size() != 2) throw fail(path + "[" + i + "]", "expected a [key, value] pair");
                        entries.add(new Object[] {pair.get(0), pair.get(1), "[" + i + "]"});
                    }
                }
                if (entries.size() > mt.cap()) throw fail(path, "at most " + mt.cap() + " entries allowed, found " + entries.size());
                Meter free = new Meter(0);
                for (Object[] e : entries) {
                    Object k = fromJson(e[0], mt.key(), path + e[2] + "(key)");
                    if (Stdlib.find(m.keys, m.len, k, mt.key(), free) >= 0) throw fail(path + e[2], "duplicate key");
                    Stdlib.mapPut(m, k, fromJson(e[1], mt.value(), path + e[2]), mt.key(), null, free);
                }
                yield m;
            }
            case Type.TupleT tt -> {
                int n = tt.elems().size();
                if (!(j instanceof List<?> l)) throw fail(path, "expected an array of " + n + " items");
                if (l.size() != n) throw fail(path, "expected exactly " + n + " items, found " + l.size());
                Object[] vals = new Object[n];
                for (int i = 0; i < n; i++) vals[i] = fromJson(l.get(i), tt.elems().get(i), path + "[" + i + "]");
                yield new StructV(vals);
            }
            case Type.EnumT et when nullable(et) != null -> {
                // JSON's null is the absent value; anything else is the value itself.
                if (j == null) yield none();
                yield new EnumV(1, new Object[] {fromJson(j, nullable(et), path)});
            }
            case Type.EnumT et -> {
                EnumDecl d = et.decl();
                if (j instanceof String name) {
                    Variant v = d.variant(name);
                    if (v == null) throw fail(path, "unknown variant \"" + name + "\" of " + d.name);
                    if (!v.payload.isEmpty()) throw fail(path, "variant " + name + " needs values: {\"" + name + "\": [...]}");
                    yield new EnumV(v.index, new Object[0]);
                }
                if (j instanceof Map<?, ?> m && m.size() == 1) {
                    String name = (String) m.keySet().iterator().next();
                    Variant v = d.variant(name);
                    if (v == null) throw fail(path, "unknown variant \"" + name + "\" of " + d.name);
                    if (!(m.get(name) instanceof List<?> vals) || vals.size() != v.payload.size()) {
                        throw fail(path, "variant " + name + " needs an array of " + v.payload.size() + " value(s)");
                    }
                    Object[] p = new Object[vals.size()];
                    for (int i = 0; i < p.length; i++) p[i] = fromJson(vals.get(i), v.payload.get(i), path + "." + name + "[" + i + "]");
                    yield new EnumV(v.index, p);
                }
                throw fail(path, "expected a variant name or {\"Variant\": [values]}");
            }
            default -> throw fail(path, "unsupported type");
        };
    }

    private static DecodeException fail(String path, String msg) {
        return new DecodeException(path + ": " + msg);
    }
}
