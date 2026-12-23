package alang.interp;

import alang.types.Type;
import java.util.*;
import java.util.function.IntFunction;

/**
 * Runtime representation of ALang values inside the reference interpreter.
 * Integers of every width are {@link Long} (u64 uses the unsigned bit pattern), floats are
 * {@link Double} (f32 values are rounded to float precision), bools are {@link Boolean}.
 * Aggregates are mutable boxes that are copied whenever ALang semantics require a copy,
 * so the interpreter faithfully implements value semantics.
 */
public final class Values {
    private Values() {}

    /**
     * A str: its first {@code len} bytes in {@code b}, and the capacity of its type. {@code b} holds at least the
     * {@code len} bytes and at most {@code cap}: it starts as long as the text and grows, through {@link #room}, only
     * as the str does, so that a str[4096] holding "ok" keeps 2 bytes, not 4096. What is past {@code len} in it means
     * nothing. The capacity, never the length of {@code b}, is what bounds the str and what copying it costs.
     */
    public static final class StrV {
        private static final byte[] NONE = new byte[0];

        public byte[] b;
        public int len;
        public final int cap;

        /** A str of capacity {@code b.length}. */
        public StrV(byte[] b, int len) {
            this(b, len, b.length);
        }

        /** A str of capacity {@code cap}, holding {@code b}, which it now owns. */
        public StrV(byte[] b, int len, int cap) {
            this.b = b;
            this.len = len;
            this.cap = cap;
        }

        /** An empty str of capacity {@code cap}. */
        public static StrV empty(int cap) {
            return new StrV(NONE, 0, cap);
        }

        /** A str of capacity {@code cap} holding a copy of the first {@code len} bytes of {@code src}. */
        public static StrV of(byte[] src, int len, int cap) {
            return new StrV(len == 0 ? NONE : Arrays.copyOf(src, len), len, cap);
        }

        /**
         * Makes {@code b} hold at least {@code n} bytes (at most {@link #cap}), keeping the first {@link #len}, and
         * returns it. It grows by half again or more, so that a str built a byte at a time is copied O(1) times a byte.
         */
        public byte[] room(int n) {
            if (n > b.length) b = Arrays.copyOf(b, Math.min(cap, Math.max(n, b.length + (b.length >> 1) + 16)));
            return b;
        }
    }

    public static final class ListV {
        public final Object[] items;
        public int len;

        public ListV(Object[] items, int len) {
            this.items = items;
            this.len = len;
        }
    }

    /**
     * A deque: {@code len} elements in a ring of {@code items.length} slots, the first at {@code head}, so that adding
     * or taking one at either end moves no other.
     */
    public static final class DequeV {
        public final Object[] items;
        public int head;
        public int len;

        public DequeV(Object[] items, int head, int len) {
            this.items = items;
            this.head = head;
            this.len = len;
        }

        /** The slot of element i, counted from the front. */
        public int slot(int i) {
            int s = head + i;
            return s >= items.length ? s - items.length : s;
        }

        public Object get(int i) {
            return items[slot(i)];
        }

        /** Its elements in order, as a list of the same capacity (which shares the elements). */
        public ListV asList() {
            Object[] out = new Object[items.length];
            for (int i = 0; i < len; i++) out[i] = get(i);
            return new ListV(out, len);
        }

        /** The deque of the elements of a list, in order, from the front of the ring. */
        public static DequeV of(ListV l) {
            return new DequeV(l.items, 0, l.len);
        }
    }

    /** A map: its first {@code len} keys in order, each with the value at the same position. A set is a ListV in order. */
    public static final class MapV {
        public final Object[] keys;
        public final Object[] vals;
        public int len;

        public MapV(Object[] keys, Object[] vals, int len) {
            this.keys = keys;
            this.vals = vals;
            this.len = len;
        }
    }

    public static final class ArrV {
        public final Object[] items;

        public ArrV(Object[] items) {
            this.items = items;
        }
    }

    public static sealed class StructV permits SecretV {
        public final Object[] fields;

        public StructV(Object[] fields) {
            this.fields = fields;
        }
    }

    /**
     * A Secret&lt;T&gt;: a struct whose one field is the value. It is told apart so that {@link #copy} can charge a str
     * in it by its capacity: the steps a call reports must not tell how long a secret is.
     */
    public static final class SecretV extends StructV {
        public SecretV(Object[] fields) {
            super(fields);
        }
    }

    public static final class EnumV {
        public final int tag;
        public final Object[] payload;

        public EnumV(int tag, Object[] payload) {
            this.tag = tag;
            this.payload = payload;
        }
    }

    /**
     * A deep copy; primitives are immutable and returned as is. Each str, list, array, map, set, struct, tuple
     * and variant it makes costs an element, what it allocates (the bytes of a str's text, not of its capacity; the
     * capacity, in slots, of a list, array, map or set), and an element for each element, field or entry it copies.
     * A str in a secret costs its capacity: see {@link SecretV}.
     */
    public static Object copy(Object v, Meter m) {
        return copy(v, m, false);
    }

    /** {@link #copy(Object, Meter)}; {@code secret} when v is in a secret. */
    private static Object copy(Object v, Meter m, boolean secret) {
        return switch (v) {
            case StrV s -> {
                m.elements(1);
                m.bytes(secret ? s.cap : s.len);
                yield StrV.of(s.b, s.len, s.cap);
            }
            case ListV l -> {
                m.elements(1);
                m.slots(l.items.length);
                yield new ListV(copy(l.items, l.len, m, secret), l.len);
            }
            case ArrV a -> {
                m.elements(1);
                m.slots(a.items.length);
                yield new ArrV(copy(a.items, a.items.length, m, secret));
            }
            case DequeV d -> {
                m.elements(1);
                m.slots(d.items.length);
                yield DequeV.of(new ListV(copy(d.asList().items, d.len, m, secret), d.len));
            }
            case SecretV s -> {
                m.elements(1);
                yield new SecretV(copy(s.fields, s.fields.length, m, true));
            }
            case StructV s -> {
                m.elements(1);
                yield new StructV(copy(s.fields, s.fields.length, m, secret));
            }
            case EnumV e -> {
                m.elements(1);
                yield new EnumV(e.tag, copy(e.payload, e.payload.length, m, secret));
            }
            case MapV mv -> {
                m.elements(1);
                m.slots(2L * mv.keys.length);
                yield new MapV(copy(mv.keys, mv.len, m, secret), copy(mv.vals, mv.len, m, secret), mv.len);
            }
            default -> v;
        };
    }

    /** A copy of {@code items} with deep copies of its first {@code n} elements, and nothing after them. */
    private static Object[] copy(Object[] items, int n, Meter m, boolean secret) {
        m.elements(n);
        Object[] out = new Object[items.length];
        for (int i = 0; i < n; i++) out[i] = copy(items[i], m, secret);
        return out;
    }

    /** Adjusts the storage capacity of a str/list value to the target type (widening), at the cost of a str's bytes or a list's new capacity. */
    public static Object coerce(Object v, Type target, Meter m) {
        if (target instanceof Type.Prim) return v;
        if (target instanceof Type.Str s && v instanceof StrV sv && sv.cap != s.cap()) {
            m.bytes(sv.len);
            return StrV.of(sv.b, sv.len, s.cap());
        }
        if ((target instanceof Type.ListT || target instanceof Type.SetT) && v instanceof ListV lv && lv.items.length != Type.capacity(target)) {
            m.slots(Type.capacity(target));
            return new ListV(Arrays.copyOf(lv.items, Type.capacity(target)), lv.len);
        }
        if (target instanceof Type.MapT mt && v instanceof MapV mv && mv.keys.length != mt.cap()) {
            m.slots(2L * mt.cap());
            return new MapV(Arrays.copyOf(mv.keys, mt.cap()), Arrays.copyOf(mv.vals, mt.cap()), mv.len);
        }
        return v;
    }

    /**
     * Whether two values of type t are equal. It costs what it compares: the bytes of two strs up to the first
     * that differs, and each element, field or entry it gets to; numbers on their own cost nothing.
     */
    public static boolean equal(Object a, Object b, Type t, Meter m) {
        return switch (t) {
            case Type.Prim p -> p.kind().isFloat ? ((Double) a).doubleValue() == ((Double) b).doubleValue() : a.equals(b);
            case Type.Str s -> {
                StrV x = (StrV) a;
                StrV y = (StrV) b;
                if (x.len != y.len) yield false;
                int k = Arrays.mismatch(x.b, 0, x.len, y.b, 0, y.len);
                m.bytes(k < 0 ? x.len : k + 1);
                yield k < 0;
            }
            case Type.ListT _, Type.ArrayT _, Type.DequeT _, Type.SetT _ -> {
                Type elem = Type.elems(t).get(0);
                yield Stdlib.length(a) == Stdlib.length(b) && allEqual(Stdlib.items(a), Stdlib.items(b), Stdlib.length(a), i -> elem, m);
            }
            case Type.StructT st -> allEqual(((StructV) a).fields, ((StructV) b).fields, st.decl().fields.size(),
                i -> st.decl().fields.get(i).type, m);
            case Type.TupleT tt -> allEqual(((StructV) a).fields, ((StructV) b).fields, tt.elems().size(), i -> tt.elems().get(i), m);
            case Type.MapT mt -> {
                MapV x = (MapV) a;
                MapV y = (MapV) b;
                yield x.len == y.len && allEqual(x.keys, y.keys, x.len, i -> mt.key(), m)
                    && allEqual(x.vals, y.vals, x.len, i -> mt.value(), m);
            }
            case Type.EnumT et -> {
                EnumV x = (EnumV) a;
                EnumV y = (EnumV) b;
                List<Type> payload = et.decl().variants.get(x.tag).payload;
                yield x.tag == y.tag && allEqual(x.payload, y.payload, payload.size(), payload::get, m);
            }
            // Two function values are equal when they are the same function.
            case Type.FnT f -> a == b;
            default -> false;
        };
    }

    /** Whether the first {@code n} elements are equal, element {@code i} having type {@code type(i)}. */
    private static boolean allEqual(Object[] x, Object[] y, int n, IntFunction<Type> type, Meter m) {
        for (int i = 0; i < n; i++) {
            m.elements(1);
            if (!equal(x[i], y[i], type.apply(i), m)) return false;
        }
        return true;
    }
}
