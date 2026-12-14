package alang.types;

import alang.ast.Ast;
import java.util.*;

/**
 * Semantic types. Every type has a size known at compile time: there are no pointers,
 * references, or dynamically sized values.
 */
public sealed interface Type {

    /**
     * A primitive type; or, with {@code distinct}, a distinct type declared as one (`type UserId = distinct i64;`), which
     * has the values and representation of {@code kind} but is equal to no other type.
     */
    record Prim(PrimKind kind, Ast.TypeAlias distinct) implements Type {
        public Prim(PrimKind kind) {
            this(kind, null);
        }

        @Override
        public String toString() {
            return distinct != null ? distinct.name : kind.name;
        }
    }

    /**
     * Text of up to {@code cap} bytes (UTF-8), stored inline. A negative {@code cap} is a `_` of a parameter's
     * type, any capacity (see {@link #anyCapacity}).
     */
    record Str(int cap) implements Type {
        @Override
        public String toString() {
            return "str[" + capText(cap) + "]";
        }
    }

    /** Between 0 and {@code cap} elements, stored inline; a negative {@code cap} is a `_`, as for {@link Str}. */
    record ListT(Type elem, int cap) implements Type {
        @Override
        public String toString() {
            return "list[" + elem + "; " + capText(cap) + "]";
        }
    }

    /** Exactly {@code len} elements, stored inline; a negative {@code len} is a `_`, as for {@link Str}. */
    record ArrayT(Type elem, int len) implements Type {
        @Override
        public String toString() {
            return "[" + elem + "; " + capText(len) + "]";
        }
    }

    /**
     * Up to {@code cap} entries from keys to values, stored inline and always in the order of their keys (the order
     * sort gives), so that iteration, printing and equality never depend on how the entries were added.
     */
    record MapT(Type key, Type value, int cap) implements Type {
        @Override
        public String toString() {
            return "map[" + key + ", " + value + "; " + capText(cap) + "]";
        }
    }

    /**
     * A double-ended queue: up to {@code cap} values in order, stored inline in a ring, so that adding or taking one at
     * either end costs the same however many it holds.
     */
    record DequeT(Type elem, int cap) implements Type {
        @Override
        public String toString() {
            return "deque[" + elem + "; " + capText(cap) + "]";
        }
    }

    /** Up to {@code cap} distinct values, stored inline in order. */
    record SetT(Type elem, int cap) implements Type {
        @Override
        public String toString() {
            return "set[" + elem + "; " + capText(cap) + "]";
        }
    }

    /**
     * The {@code index}-th type parameter of a function ({@code owner}), as in fn first<T>(xs: list[T; _]) -> T:
     * while the function is checked as written, a type of its own that can only be copied, compared with == and
     * printed; each call fixes it, and runs a copy of the function made for that type.
     */
    record TypeVar(String name, int index, Object owner) implements Type {
        @Override
        public String toString() {
            return name;
        }
    }

    /**
     * A function, as a value: fn(i64, i64) -> bool. A parameter of this type takes a function by its name (each call
     * then runs a copy of its function made for it) or a function value; a variable, field or element holds a value.
     */
    record FnT(List<Type> params, Type ret) implements Type {
        @Override
        public String toString() {
            String ps = String.join(", ", params.stream().map(Type::toString).toList());
            return "fn(" + ps + ")" + (ret instanceof Void ? "" : " -> " + ret);
        }
    }

    /**
     * Whether {@code t} is a Secret<T>: the built-in struct whose value a program can store and pass on, to a host fn
     * among others, but never print, compare, return from a tool or look into, except through declassify().
     */
    static boolean isSecret(Type t) {
        return t instanceof StructT s && Ast.origin(s.decl()) instanceof Ast.StructDecl d && d.builtin && d.name.equals("Secret");
    }

    /**
     * Whether a value of type {@code t} holds a secret anywhere: in itself, an element, a field or a variant's payload. A
     * struct or enum that contains itself (E0403) is looked into once.
     */
    static boolean holdsSecret(Type t) {
        return holdsSecret(t, new HashSet<>());
    }

    private static boolean holdsSecret(Type t, Set<Ast.Item> seen) {
        return switch (t) {
            case StructT s when isSecret(s) -> true;
            case StructT s -> seen.add(s.decl()) && s.decl().fields.stream().anyMatch(f -> holdsSecret(f.type, seen));
            case EnumT e -> seen.add(e.decl())
                && e.decl().variants.stream().anyMatch(v -> v.payload.stream().anyMatch(p -> holdsSecret(p, seen)));
            case ListT l -> holdsSecret(l.elem(), seen);
            case ArrayT a -> holdsSecret(a.elem(), seen);
            case TupleT tt -> tt.elems().stream().anyMatch(e -> holdsSecret(e, seen));
            case MapT m -> holdsSecret(m.key(), seen) || holdsSecret(m.value(), seen);
            case SetT st -> holdsSecret(st.elem(), seen);
            case DequeT d -> holdsSecret(d.elem(), seen);
            default -> false;
        };
    }

    /** Whether a type parameter occurs anywhere in {@code t}. */
    static boolean hasTypeVar(Type t) {
        return switch (t) {
            case TypeVar v -> true;
            case ListT l -> hasTypeVar(l.elem());
            case ArrayT a -> hasTypeVar(a.elem());
            case TupleT tt -> tt.elems().stream().anyMatch(Type::hasTypeVar);
            case MapT m -> hasTypeVar(m.key()) || hasTypeVar(m.value());
            case SetT s -> hasTypeVar(s.elem());
            case DequeT d -> hasTypeVar(d.elem());
            case FnT f -> f.params().stream().anyMatch(Type::hasTypeVar) || hasTypeVar(f.ret());
            case StructT st -> typeArgs(st).stream().anyMatch(Type::hasTypeVar);
            case EnumT e -> typeArgs(e).stream().anyMatch(Type::hasTypeVar);
            default -> false;
        };
    }

    /** {@code t} with each type parameter of {@code owner} replaced by its type in {@code types}, by index. */
    static Type substituteTypes(Type t, Object owner, java.util.Map<Integer, Type> types) {
        return switch (t) {
            case TypeVar v when v.owner() == owner && types.containsKey(v.index()) -> types.get(v.index());
            case ListT l -> new ListT(substituteTypes(l.elem(), owner, types), l.cap());
            case ArrayT a -> new ArrayT(substituteTypes(a.elem(), owner, types), a.len());
            case TupleT tt -> new TupleT(tt.elems().stream().map(e -> substituteTypes(e, owner, types)).toList());
            case MapT m -> new MapT(substituteTypes(m.key(), owner, types), substituteTypes(m.value(), owner, types), m.cap());
            case SetT s -> new SetT(substituteTypes(s.elem(), owner, types), s.cap());
            case DequeT d -> new DequeT(substituteTypes(d.elem(), owner, types), d.cap());
            case FnT f -> new FnT(f.params().stream().map(e -> substituteTypes(e, owner, types)).toList(),
                substituteTypes(f.ret(), owner, types));
            case StructT st when !typeArgs(st).isEmpty() ->
                withTypeArgs(st, typeArgs(st).stream().map(e -> substituteTypes(e, owner, types)).toList());
            case EnumT et when !typeArgs(et).isEmpty() ->
                withTypeArgs(et, typeArgs(et).stream().map(e -> substituteTypes(e, owner, types)).toList());
            default -> t;
        };
    }

    /** A tuple of two or more values of the given types: (i64, str[8]). Its elements are read as t.0, t.1, ... */
    record TupleT(List<Type> elems) implements Type {
        @Override
        public String toString() {
            return "(" + String.join(", ", elems.stream().map(Type::toString).toList()) + ")";
        }
    }

    /**
     * The capacity that the {@code i}-th `_` (from 0) of a function's parameter types stands for: inside the
     * function it is unknown, and each call fixes it.
     */
    static int anyCapacity(int i) {
        return -1 - i;
    }

    private static String capText(int cap) {
        return cap < 0 ? "_" : String.valueOf(cap);
    }

    /** Whether a `_` capacity or length occurs anywhere in {@code t}. */
    static boolean hasAnyCapacity(Type t) {
        return switch (t) {
            case Str s -> s.cap() < 0;
            case ListT l -> l.cap() < 0 || hasAnyCapacity(l.elem());
            case ArrayT a -> a.len() < 0 || hasAnyCapacity(a.elem());
            case TupleT tt -> tt.elems().stream().anyMatch(Type::hasAnyCapacity);
            case MapT m -> m.cap() < 0 || hasAnyCapacity(m.key()) || hasAnyCapacity(m.value());
            case SetT s -> s.cap() < 0 || hasAnyCapacity(s.elem());
            case DequeT d -> d.cap() < 0 || hasAnyCapacity(d.elem());
            default -> false;
        };
    }

    /** {@code t} with each `_` whose index {@code caps} has replaced by what it maps it to; the others stay. */
    static Type substituteCaps(Type t, Map<Integer, Integer> caps) {
        java.util.function.IntUnaryOperator f = c -> c < 0 && caps.get(-1 - c) != null ? caps.get(-1 - c) : c;
        return switch (t) {
            case Str s -> new Str(f.applyAsInt(s.cap()));
            case ListT l -> new ListT(substituteCaps(l.elem(), caps), f.applyAsInt(l.cap()));
            case ArrayT a -> new ArrayT(substituteCaps(a.elem(), caps), f.applyAsInt(a.len()));
            case TupleT tt -> new TupleT(tt.elems().stream().map(e -> substituteCaps(e, caps)).toList());
            case MapT m -> new MapT(substituteCaps(m.key(), caps), substituteCaps(m.value(), caps), f.applyAsInt(m.cap()));
            case SetT s -> new SetT(substituteCaps(s.elem(), caps), f.applyAsInt(s.cap()));
            case DequeT d -> new DequeT(substituteCaps(d.elem(), caps), f.applyAsInt(d.cap()));
            default -> t;
        };
    }

    /** {@code t} with the {@code i}-th `_` replaced by {@code caps.get(i)}. */
    static Type substitute(Type t, List<Integer> caps) {
        return switch (t) {
            case Str s -> s.cap() < 0 ? new Str(caps.get(-1 - s.cap())) : s;
            case ListT l -> new ListT(substitute(l.elem(), caps), l.cap() < 0 ? caps.get(-1 - l.cap()) : l.cap());
            case ArrayT a -> new ArrayT(substitute(a.elem(), caps), a.len() < 0 ? caps.get(-1 - a.len()) : a.len());
            case TupleT tt -> new TupleT(tt.elems().stream().map(e -> substitute(e, caps)).toList());
            case MapT m -> new MapT(substitute(m.key(), caps), substitute(m.value(), caps), m.cap() < 0 ? caps.get(-1 - m.cap()) : m.cap());
            case SetT s -> new SetT(substitute(s.elem(), caps), s.cap() < 0 ? caps.get(-1 - s.cap()) : s.cap());
            case DequeT d -> new DequeT(substitute(d.elem(), caps), d.cap() < 0 ? caps.get(-1 - d.cap()) : d.cap());
            default -> t;
        };
    }

    /**
     * Matches the type of an argument against that of a parameter with `_`s, and records in {@code caps} what
     * each `_` stands for. A `mut` argument must have exactly the parameter's type, apart from its `_`s; a
     * read-only one may also have a smaller capacity where the parameter's is a number, as for {@link #assignable}.
     * The elements of a list or array always have exactly the element type.
     */
    static boolean bind(Type param, Type arg, boolean exact, Map<Integer, Integer> caps) {
        return bind(param, arg, exact, caps, null, null);
    }

    /**
     * As {@link #bind(Type, Type, boolean, Map)}, and also records in {@code types} what each type parameter of
     * {@code owner} stands for: the type of the first argument that gives it, which the others must then have.
     */
    static boolean bind(Type param, Type arg, boolean exact, Map<Integer, Integer> caps, Object owner, Map<Integer, Type> types) {
        if (isError(param) || isError(arg)) return true;
        if (param instanceof TypeVar v && v.owner() == owner && types != null) {
            // An argument typed from the parameter itself, as `[]` is for list[T; 4], says nothing of what T is: leave it
            // unbound, so that the call is reported, rather than standing for itself in the caller.
            if (arg instanceof TypeVar a && a.owner() == owner) return true;
            Type bound = types.get(v.index());
            if (bound == null) {
                types.put(v.index(), arg);
                return true;
            }
            return exact ? bound.equals(arg) : assignable(arg, bound);
        }
        if (!hasAnyCapacity(param) && (types == null || !hasTypeVar(param))) return exact ? param.equals(arg) : assignable(arg, param);
        return switch (param) {
            case Str p when arg instanceof Str a -> {
                if (p.cap() >= 0) yield exact ? p.cap() == a.cap() : a.cap() >= 0 && a.cap() <= p.cap();
                yield bindCap(p.cap(), a.cap(), exact, caps);
            }
            case ListT p when arg instanceof ListT a -> bind(p.elem(), a.elem(), true, caps, owner, types) && bindCap(p.cap(), a.cap(), exact, caps);
            case ArrayT p when arg instanceof ArrayT a -> bind(p.elem(), a.elem(), true, caps, owner, types) && bindCap(p.len(), a.len(), true, caps);
            case MapT p when arg instanceof MapT a -> bind(p.key(), a.key(), true, caps, owner, types) && bind(p.value(), a.value(), true, caps, owner, types)
                && bindCap(p.cap(), a.cap(), exact, caps);
            case SetT p when arg instanceof SetT a -> bind(p.elem(), a.elem(), true, caps, owner, types) && bindCap(p.cap(), a.cap(), exact, caps);
            // A deque's ring is laid out by its capacity: it binds exactly, as an array's length does.
            case DequeT p when arg instanceof DequeT a -> bind(p.elem(), a.elem(), true, caps, owner, types) && bindCap(p.cap(), a.cap(), true, caps);
            case TupleT p when arg instanceof TupleT a && p.elems().size() == a.elems().size() -> {
                for (int i = 0; i < p.elems().size(); i++) {
                    if (!bind(p.elems().get(i), a.elems().get(i), true, caps, owner, types)) yield false;
                }
                yield true;
            }
            // Option<T> and Option<i64>: instances of one declaration, whose type arguments bind as a tuple's elements do.
            case StructT p when arg instanceof StructT a && Ast.origin(p.decl()) == Ast.origin(a.decl()) -> bindAll(typeArgs(p), typeArgs(a), caps, owner, types);
            case EnumT p when arg instanceof EnumT a && Ast.origin(p.decl()) == Ast.origin(a.decl()) -> bindAll(typeArgs(p), typeArgs(a), caps, owner, types);
            // A type parameter of the function the call is in, `T` of a generic function passing its own T on: itself.
            case TypeVar p -> p.equals(arg);
            default -> false;
        };
    }

    private static boolean bindAll(List<Type> params, List<Type> args, Map<Integer, Integer> caps, Object owner, Map<Integer, Type> types) {
        if (params.size() != args.size()) return false;
        for (int i = 0; i < params.size(); i++) if (!bind(params.get(i), args.get(i), true, caps, owner, types)) return false;
        return true;
    }

    private static boolean bindCap(int param, int arg, boolean exact, Map<Integer, Integer> caps) {
        if (param < 0) {
            // A named capacity, N of fn f<N>, may stand in two places: both must give it the same value.
            Integer before = caps.putIfAbsent(-1 - param, arg);
            return before == null || before == arg;
        }
        return exact ? param == arg : arg >= 0 && arg <= param;
    }

    record StructT(Ast.StructDecl decl) implements Type {
        @Override
        public String toString() {
            return decl.name + typeArgsText(decl.generics);
        }
    }

    record EnumT(Ast.EnumDecl decl) implements Type {
        @Override
        public String toString() {
            return decl.name + typeArgsText(decl.generics);
        }
    }

    /** The type arguments of an instance as written after its name, <i64, bool>; "" for a declaration without. */
    private static String typeArgsText(Ast.Generics g) {
        if (g.origin != null) return "<" + String.join(", ", g.args.stream().map(Type::toString).toList()) + ">";
        return g.params.isEmpty() ? "" : "<" + String.join(", ", g.params) + ">";
    }

    /** The type arguments of an instance of a struct or enum with type parameters; empty for any other type. */
    static List<Type> typeArgs(Type t) {
        return switch (t) {
            case StructT s -> s.decl().generics.args;
            case EnumT e -> e.decl().generics.args;
            default -> List.of();
        };
    }

    /** The same struct or enum with other type arguments, or ERROR if it cannot have them (it would contain itself). */
    private static Type withTypeArgs(Type t, List<Type> args) {
        if (args.equals(typeArgs(t))) return t;
        Ast.Generics g = t instanceof StructT s ? s.decl().generics : ((EnumT) t).decl().generics;
        Ast.Item inst = Ast.generics(g.origin).instantiate.apply(args);
        if (inst == null) return ERROR;
        return inst instanceof Ast.StructDecl sd ? new StructT(sd) : new EnumT((Ast.EnumDecl) inst);
    }

    record Void() implements Type {
        @Override
        public String toString() {
            return "void";
        }
    }

    /** Produced after an error was reported; compatible with everything to avoid cascades. */
    record Error() implements Type {
        @Override
        public String toString() {
            return "<error>";
        }
    }

    Type BOOL = new Prim(PrimKind.BOOL);
    Type I8 = new Prim(PrimKind.I8);
    Type I16 = new Prim(PrimKind.I16);
    Type I32 = new Prim(PrimKind.I32);
    Type I64 = new Prim(PrimKind.I64);
    Type U8 = new Prim(PrimKind.U8);
    Type U16 = new Prim(PrimKind.U16);
    Type U32 = new Prim(PrimKind.U32);
    Type U64 = new Prim(PrimKind.U64);
    Type F32 = new Prim(PrimKind.F32);
    Type F64 = new Prim(PrimKind.F64);
    Type VOID = new Void();
    Type ERROR = new Error();

    static Type prim(PrimKind k) {
        return new Prim(k);
    }

    static boolean isInt(Type t) {
        return t instanceof Prim p && p.kind().isInt();
    }

    static boolean isFloat(Type t) {
        return t instanceof Prim p && p.kind().isFloat;
    }

    static boolean isNumeric(Type t) {
        return t instanceof Prim p && p.kind().isNumeric();
    }

    static boolean isBool(Type t) {
        return t instanceof Prim p && p.kind() == PrimKind.BOOL;
    }

    static boolean isError(Type t) {
        return t instanceof Error;
    }

    /** Whether values of t are stored and passed as a whole: anything but a number, bool or function value. */
    static boolean isAggregate(Type t) {
        return !(t instanceof Prim) && !(t instanceof Void) && !(t instanceof Error) && !(t instanceof FnT);
    }

    static PrimKind kind(Type t) {
        return t instanceof Prim p ? p.kind() : null;
    }

    /** Can a value of type {@code from} be stored where {@code to} is expected? */
    static boolean assignable(Type from, Type to) {
        if (isError(from) || isError(to)) return true;
        if (from.equals(to)) return true;
        if (from instanceof Str a && to instanceof Str b) return fits(a.cap(), b.cap());
        if (from instanceof ListT a && to instanceof ListT b) return a.elem().equals(b.elem()) && fits(a.cap(), b.cap());
        if (from instanceof MapT a && to instanceof MapT b) {
            return a.key().equals(b.key()) && a.value().equals(b.value()) && fits(a.cap(), b.cap());
        }
        if (from instanceof SetT a && to instanceof SetT b) return a.elem().equals(b.elem()) && fits(a.cap(), b.cap());
        return false;
    }

    /**
     * Whether every value of capacity {@code from} fits capacity {@code to}. A `_` capacity is unknown: only
     * an empty value (capacity 0) is sure to fit it, and it fits nothing but itself.
     */
    private static boolean fits(int from, int to) {
        if (to < 0) return from == to || from == 0;
        return from >= 0 && from <= to;
    }

    /** Can values of these two types be compared with == and != ? */
    static boolean comparable(Type a, Type b) {
        if (isError(a) || isError(b)) return true;
        if (a instanceof Void || b instanceof Void) return false;
        if (a.equals(b)) return true;
        if (a instanceof Str && b instanceof Str) return true;
        if (a instanceof MapT ma && b instanceof MapT mb) return ma.key().equals(mb.key()) && ma.value().equals(mb.value());
        if (a instanceof SetT sa && b instanceof SetT sb) return sa.elem().equals(sb.elem());
        if (a instanceof DequeT da && b instanceof DequeT db) return da.elem().equals(db.elem());
        return a instanceof ListT la && b instanceof ListT lb && la.elem().equals(lb.elem());
    }

    /** Element type when indexing or iterating, or null. */
    static Type elementOf(Type t) {
        if (t instanceof ArrayT a) return a.elem();
        if (t instanceof ListT l) return l.elem();
        if (t instanceof DequeT d) return d.elem();
        if (t instanceof Str) return U8;
        return null;
    }

    /** The capacity of a str, list, map or set type. */
    static int capacity(Type t) {
        return switch (t) {
            case Str s -> s.cap();
            case MapT m -> m.cap();
            case SetT s -> s.cap();
            case DequeT d -> d.cap();
            default -> ((ListT) t).cap();
        };
    }
}
