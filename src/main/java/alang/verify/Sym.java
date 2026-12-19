package alang.verify;

import alang.types.PrimKind;
import alang.types.Type;
import java.util.*;

/**
 * What the verifier knows about a value: a symbolic value over the prover's integer variables. An integer is a linear
 * term, a bool a formula, a str, list or array its length (its elements are read through {@link #key}s, so the same
 * element of the same version reads the same), a struct or tuple its parts, an enum value its variant. Anything else
 * is opaque: a value of its own, equal only to itself.
 */
sealed interface Sym {
    /** An integer of kind {@code kind}, whose value is {@code term}. */
    record Int(Linear term, PrimKind kind) implements Sym {}

    record Bool(Formula f) implements Sym {}

    /**
     * A str, list, array or deque of {@code len} elements and capacity {@code cap} (-1 where it has none, as for an
     * array): elements of {@code elem}, the same as those of every other Seq of the same {@code version}.
     */
    record Seq(Linear len, int cap, int version, Type elem) implements Sym {}

    /** A struct or tuple: its parts, in the order of the type's fields or elements. */
    record Rec(List<Sym> parts) implements Sym {}

    /**
     * An enum value: the index of its variant is {@code tag}; {@code known} is that index where the verifier knows it
     * (and {@code payload} then the variant's payload), else -1.
     */
    record Enum(Linear tag, int known, List<Sym> payload) implements Sym {}

    /** A value the verifier does not follow, such as a float, map or function: {@code id} tells it apart. */
    record Opaque(int id) implements Sym {}

    /**
     * A key under which equal values are equal: two calls of a pure function with arguments of the same keys give the
     * same result, and two reads of an element of the same version at the same index the same element.
     */
    default String key() {
        return switch (this) {
            case Int i -> "i(" + i.term + ")";
            case Bool b -> "b(" + b.f + ")";
            case Seq s -> "s(" + s.version + "," + s.len + ")";
            case Rec r -> {
                StringJoiner j = new StringJoiner(",", "r(", ")");
                for (Sym p : r.parts) j.add(p.key());
                yield j.toString();
            }
            case Enum e -> {
                StringJoiner j = new StringJoiner(",", "e(" + e.tag + ":" + e.known + ":", ")");
                for (Sym p : e.payload) j.add(p.key());
                yield j.toString();
            }
            case Opaque o -> "o" + o.id;
        };
    }
}
