package alang.interp;

/**
 * The regular expressions of re_match and re_find: a byte-level pattern compiled to a small program and run by a
 * Pike VM (Thompson's simulation of an NFA, with priorities), so that matching takes time linear in the text for
 * a given pattern and memory fixed by the limits below. The C prelude has the same compiler and machine, step for
 * step, so that both backends accept the same patterns, give the same matches and report the same errors.
 *
 * <p>The syntax: a byte matches itself; `.` any byte but '\n'; `[abc]`, `[a-z]`, `[^...]` a class; `\d \w \s` and
 * `\D \W \S` the usual classes (ASCII); `\n \t \r \0` and `\` before any other character that is not a letter or a
 * digit that character; `^` and `$` the start and end of the text; `( )` a group, `(?: )` one that captures nothing
 * (the groups are numbered by their `(` for re_captures); `|` alternatives; `*`, `+`, `?`
 * and `{m}`, `{m,}`, `{m,n}` (m and n at most 100) repetition, greedy. A match is leftmost, and among the matches
 * that start there the one that prefers the left alternative and repeats as often as it can, as in Perl; as in
 * Perl, too, an iteration that matches the empty text ends its repetition ({@code (a*|b)*} finds 0..1 in "ab").
 * Two cases differ from Perl, as each split runs once per byte: a later copy of {m,n} is tried after an earlier
 * one matched the empty text, and an iteration that would match the empty text through an alternative that the
 * iteration before it went through at the same byte is not tried first ({@code ((|a)(|c))+}).
 */
public final class Regex {
    private Regex() {}

    /** The longest pattern, in bytes. */
    public static final int MAX_PATTERN = 256;
    /** The most instructions a pattern compiles to, with its repetitions written out. */
    public static final int MAX_PROGRAM = 1024;
    /** The most character classes a pattern has (each \d and the like counts as one). */
    public static final int MAX_CLASSES = 64;
    /** The deepest nesting of groups. */
    public static final int MAX_DEPTH = 32;
    /** The largest count of a repetition {m,n}. */
    public static final int MAX_REPEAT = 100;
    /** The most groups that capture in a pattern of re_captures. */
    public static final int MAX_GROUPS = 9;

    // Instructions.
    static final int CHAR = 0;
    static final int ANY = 1;
    static final int CLASS = 2;
    static final int SPLIT = 3;
    static final int JMP = 4;
    static final int MATCH = 5;
    static final int BOL = 6;
    static final int EOL = 7;
    /**
     * The capture slots the C backend gives each thread of re_captures stored in a list of capacity {@code listCap}: two
     * for each group the list has room for besides the whole match, up to {@link #MAX_GROUPS}, and at least one.
     */
    public static int captureSlots(int listCap) {
        return Math.max(1, 2 * (int) Math.min(listCap - 1L, MAX_GROUPS));
    }

    /** Records the position in the capture slot x: only in a program compiled for re_captures. */
    static final int SAVE = 8;

    // Nodes of the parsed pattern.
    private static final int N_LIT = 0;
    private static final int N_ANY = 1;
    private static final int N_CLASS = 2;
    private static final int N_BOL = 3;
    private static final int N_EOL = 4;
    private static final int N_CAT = 5;
    private static final int N_ALT = 6;
    private static final int N_REPEAT = 7;
    private static final int N_EMPTY = 8;
    /** A group that captures, compiled for re_captures: a, the group inside; b, its number from 1. */
    private static final int N_GROUP = 9;

    /** A pattern that is not valid: why, and the byte of the pattern where that was found. */
    public static final class BadPattern extends RuntimeException {
        public final int at;

        BadPattern(String why, int at) {
            super(why, null, false, false);
            this.at = at;
        }
    }

    /**
     * A compiled pattern: its instructions (op, x, y), its classes, 256 bits each, and the number of its groups that
     * capture (counted whether or not it was compiled to record them).
     */
    public static final class Program {
        final int[] op;
        final int[] x;
        final int[] y;
        final int n;
        final long[][] classes;
        public final int groups;

        Program(int[] op, int[] x, int[] y, int n, long[][] classes, int groups) {
            this.op = op;
            this.x = x;
            this.y = y;
            this.n = n;
            this.classes = classes;
            this.groups = groups;
        }
    }

    // ------------------------------------------------------------------ parsing

    private static final class Parser {
        final byte[] p;
        final int len;
        int pos;
        int depth;
        // Nodes: kind, a, b, and for a repetition its counts.
        final int[] kind;
        final int[] a;
        final int[] b;
        final int[] min;
        final int[] max;
        /**
         * Whether a node can only ever compile to instructions that consume nothing and lead to the next one: the
         * empty pattern, a sequence of such nodes, a repetition of one, x{0}. The emitter leaves such a node out, which
         * matches the same, and so every node it does write out adds an instruction: compiling takes time bounded
         * by {@link #MAX_PROGRAM}, where ((((){100}){100}){100}){100} would otherwise loop 100^4 times writing
         * out nothing.
         */
        final boolean[] blank;
        int nodes;
        final long[][] classes = new long[MAX_CLASSES][];
        int nclasses;
        /** Whether groups that capture become N_GROUP nodes (for re_captures), and how many there are. */
        final boolean captures;
        int groups;

        Parser(byte[] p, int len, boolean captures) {
            this.p = p;
            this.len = len;
            this.captures = captures;
            int cap = 2 * len + 2;
            kind = new int[cap];
            a = new int[cap];
            b = new int[cap];
            min = new int[cap];
            max = new int[cap];
            blank = new boolean[cap];
        }

        int node(int k, int na, int nb) {
            kind[nodes] = k;
            a[nodes] = na;
            b[nodes] = nb;
            // A group that captures records where it matched, even the empty text: never blank.
            blank[nodes] = k == N_EMPTY || k == N_CAT && blank[na] && blank[nb] || k == N_REPEAT && blank[na];
            return nodes++;
        }

        int newClass(int at) {
            if (nclasses == MAX_CLASSES) throw new BadPattern("more than " + MAX_CLASSES + " classes", at);
            classes[nclasses] = new long[4];
            return nclasses++;
        }

        int alt() {
            int left = concat();
            while (pos < len && p[pos] == '|') {
                pos++;
                int right = concat();
                left = node(N_ALT, left, right);
            }
            return left;
        }

        int concat() {
            int left = -1;
            while (pos < len && p[pos] != '|' && p[pos] != ')') {
                int r = repeat();
                left = left < 0 ? r : node(N_CAT, left, r);
            }
            return left < 0 ? node(N_EMPTY, 0, 0) : left;
        }

        int repeat() {
            int start = pos;
            int atom = atom();
            if (pos >= len) return atom;
            int c = p[pos] & 0xFF;
            int lo;
            int hi;
            if (c == '*') {
                lo = 0;
                hi = -1;
                pos++;
            } else if (c == '+') {
                lo = 1;
                hi = -1;
                pos++;
            } else if (c == '?') {
                lo = 0;
                hi = 1;
                pos++;
            } else if (c == '{') {
                int at = pos;
                pos++;
                lo = number(at);
                hi = lo;
                if (pos < len && p[pos] == ',') {
                    pos++;
                    hi = pos < len && p[pos] == '}' ? -1 : number(at);
                }
                if (pos >= len || p[pos] != '}' || hi >= 0 && hi < lo) throw new BadPattern("bad repetition count", at);
                pos++;
            } else {
                return atom;
            }
            int k = kind[atom];
            if (k == N_BOL || k == N_EOL || k == N_EMPTY && start == pos) throw new BadPattern("nothing to repeat", start);
            if (pos < len && (p[pos] == '*' || p[pos] == '+' || p[pos] == '?' || p[pos] == '{')) {
                throw new BadPattern("nothing to repeat", pos);
            }
            int r = node(N_REPEAT, atom, 0);
            min[r] = lo;
            max[r] = hi;
            if (hi == 0) blank[r] = true;  // x{0} is written out as nothing
            return r;
        }

        int number(int at) {
            int n = 0;
            int digits = 0;
            while (pos < len && p[pos] >= '0' && p[pos] <= '9') {
                n = n * 10 + (p[pos] - '0');
                if (n > MAX_REPEAT) throw new BadPattern("bad repetition count", at);
                pos++;
                digits++;
            }
            if (digits == 0) throw new BadPattern("bad repetition count", at);
            return n;
        }

        int atom() {
            int at = pos;
            int c = p[pos++] & 0xFF;
            return switch (c) {
                case '(' -> {
                    if (++depth > MAX_DEPTH) throw new BadPattern("groups nested more than " + MAX_DEPTH + " deep", at);
                    boolean capture = !(pos + 1 < len && p[pos] == '?' && p[pos + 1] == ':');
                    int group = 0;
                    if (capture) {
                        group = ++groups;
                        if (captures && group > MAX_GROUPS) throw new BadPattern("more than " + MAX_GROUPS + " groups that capture", at);
                    } else {
                        pos += 2;
                    }
                    int inner = alt();
                    if (pos >= len || p[pos] != ')') throw new BadPattern("missing )", at);
                    pos++;
                    depth--;
                    yield captures && capture ? node(N_GROUP, inner, group) : inner;
                }
                case ')' -> throw new BadPattern("unmatched )", at);
                case '*', '+', '?', '{' -> throw new BadPattern("nothing to repeat", at);
                case '.' -> node(N_ANY, 0, 0);
                case '^' -> node(N_BOL, 0, 0);
                case '$' -> node(N_EOL, 0, 0);
                case '[' -> node(N_CLASS, bracket(at), 0);
                case '\\' -> {
                    if (pos >= len) throw new BadPattern("escape at the end of the pattern", at);
                    int e = p[pos++] & 0xFF;
                    int cls = shorthand(e, at);
                    if (cls >= 0) yield node(N_CLASS, cls, 0);
                    yield node(N_LIT, escaped(e, at), 0);
                }
                default -> node(N_LIT, c, 0);
            };
        }

        /** The class of `\d \w \s \D \W \S`, made now; -1 for any other escape. */
        int shorthand(int e, int at) {
            int lower = e | 0x20;
            if (lower != 'd' && lower != 'w' && lower != 's') return -1;
            int k = newClass(at);
            addShorthand(classes[k], lower);
            if (e != lower) invert(classes[k]);
            return k;
        }

        /** The byte an escape other than a class stands for. */
        static int escaped(int e, int at) {
            return switch (e) {
                case 'n' -> '\n';
                case 't' -> '\t';
                case 'r' -> '\r';
                case '0' -> 0;
                default -> {
                    if (e >= '0' && e <= '9' || e >= 'a' && e <= 'z' || e >= 'A' && e <= 'Z') {
                        throw new BadPattern("unknown escape \\" + (char) e, at);
                    }
                    yield e;
                }
            };
        }

        /** `[...]`, the `[` at {@code at} read already: the index of its class. */
        int bracket(int at) {
            int k = newClass(at);
            long[] set = classes[k];
            boolean negate = pos < len && p[pos] == '^';
            if (negate) pos++;
            boolean first = true;
            while (true) {
                if (pos >= len) throw new BadPattern("missing ]", at);
                int c = p[pos] & 0xFF;
                if (c == ']' && !first) {
                    pos++;
                    break;
                }
                first = false;
                int itemAt = pos;
                pos++;
                int lo;
                if (c == '\\') {
                    if (pos >= len) throw new BadPattern("escape at the end of the pattern", itemAt);
                    int e = p[pos++] & 0xFF;
                    int lower = e | 0x20;
                    if (lower == 'd' || lower == 'w' || lower == 's') {
                        long[] sh = new long[4];
                        addShorthand(sh, lower);
                        if (e != lower) invert(sh);
                        for (int i = 0; i < 4; i++) set[i] |= sh[i];
                        continue;
                    }
                    lo = escaped(e, itemAt);
                } else {
                    lo = c;
                }
                int hi = lo;
                if (pos + 1 < len && p[pos] == '-' && p[pos + 1] != ']') {
                    pos++;
                    int d = p[pos++] & 0xFF;
                    if (d == '\\') {
                        if (pos >= len) throw new BadPattern("escape at the end of the pattern", pos - 1);
                        int e = p[pos++] & 0xFF;
                        if (((e | 0x20) == 'd' || (e | 0x20) == 'w' || (e | 0x20) == 's')) throw new BadPattern("bad range in a class", itemAt);
                        d = escaped(e, pos - 2);
                    }
                    hi = d;
                    if (hi < lo) throw new BadPattern("bad range in a class", itemAt);
                }
                for (int v = lo; v <= hi; v++) set[v >> 6] |= 1L << (v & 63);
            }
            if (negate) invert(set);
            return k;
        }

        static void addShorthand(long[] set, int kind) {
            for (int v = 0; v < 256; v++) {
                boolean in = switch (kind) {
                    case 'd' -> v >= '0' && v <= '9';
                    case 'w' -> v >= '0' && v <= '9' || v >= 'a' && v <= 'z' || v >= 'A' && v <= 'Z' || v == '_';
                    default -> v == ' ' || v == '\t' || v == '\n' || v == '\r' || v == 0x0B || v == 0x0C;
                };
                if (in) set[v >> 6] |= 1L << (v & 63);
            }
        }

        static void invert(long[] set) {
            for (int i = 0; i < 4; i++) set[i] = ~set[i];
        }
    }

    // ------------------------------------------------------------------ compiling

    private static final class Emitter {
        final Parser t;
        final int[] op = new int[MAX_PROGRAM];
        final int[] x = new int[MAX_PROGRAM];
        final int[] y = new int[MAX_PROGRAM];
        int n;

        Emitter(Parser t) {
            this.t = t;
        }

        int emit(int o, int a, int b) {
            if (n == MAX_PROGRAM) {
                throw new BadPattern("more than " + MAX_PROGRAM + " instructions once its repetitions are written out", 0);
            }
            op[n] = o;
            x[n] = a;
            y[n] = b;
            return n++;
        }

        /** Emits node k; an explicit stack would do the same, but a pattern nests at most a few hundred nodes. */
        void node(int k) {
            if (t.blank[k]) return;
            switch (t.kind[k]) {
                case N_LIT -> emit(CHAR, t.a[k], 0);
                case N_ANY -> emit(ANY, 0, 0);
                case N_CLASS -> emit(CLASS, t.a[k], 0);
                case N_BOL -> emit(BOL, 0, 0);
                case N_EOL -> emit(EOL, 0, 0);
                case N_GROUP -> {
                    emit(SAVE, 2 * (t.b[k] - 1), 0);
                    node(t.a[k]);
                    emit(SAVE, 2 * (t.b[k] - 1) + 1, 0);
                }
                case N_CAT -> {
                    node(t.a[k]);
                    node(t.b[k]);
                }
                case N_ALT -> {
                    int split = emit(SPLIT, 0, 0);
                    x[split] = n;
                    node(t.a[k]);
                    int jmp = emit(JMP, 0, 0);
                    y[split] = n;
                    node(t.b[k]);
                    x[jmp] = n;
                }
                default -> {
                    int sub = t.a[k];
                    for (int i = 0; i < t.min[k]; i++) node(sub);
                    if (t.max[k] < 0) {
                        // x*: L1: split L2, L3; L2: x; jmp L1; L3:
                        int split = emit(SPLIT, 0, 0);
                        x[split] = n;
                        node(sub);
                        emit(JMP, split, 0);
                        y[split] = n;
                    } else {
                        for (int i = t.min[k]; i < t.max[k]; i++) {
                            // x?: split L1, L2; L1: x; L2:
                            int split = emit(SPLIT, 0, 0);
                            x[split] = n;
                            node(sub);
                            y[split] = n;
                        }
                    }
                }
            }
        }
    }

    /** Compiles the first {@code len} bytes of a pattern, or throws why it is not valid. */
    public static Program compile(byte[] p, int len) {
        return compile(p, len, false);
    }

    /**
     * Compiles the first {@code len} bytes of a pattern, or throws why it is not valid; with {@code captures}, for
     * {@link #captures}: each group that captures is written out between two SAVE instructions, and there may be at
     * most {@link #MAX_GROUPS} of them.
     */
    public static Program compile(byte[] p, int len, boolean captures) {
        if (len > MAX_PATTERN) throw new BadPattern("longer than " + MAX_PATTERN + " bytes", 0);
        Parser parser = new Parser(p, len, captures);
        int root = parser.alt();
        if (parser.pos < len) throw new BadPattern("unmatched )", parser.pos);
        Emitter e = new Emitter(parser);
        e.node(root);
        e.emit(MATCH, 0, 0);
        return new Program(e.op, e.x, e.y, e.n, parser.classes, parser.groups);
    }

    // ------------------------------------------------------------------ matching

    /**
     * Runs a program on the first {@code len} bytes of {@code s}. With {@code whole}, whether it matches all of them;
     * otherwise where its leftmost match starts and ends, as start * 2^32 + end, or -1 for none. Each thread it
     * steps costs an element of the meter.
     */
    public static long run(Program prog, byte[] s, int len, boolean whole, Meter meter) {
        return run(prog, s, len, whole, 0, -1, meter);
    }

    /**
     * As {@link #run}, looking for a match that starts at {@code begin} or after it (^ still matches only at 0), and
     * passing over an empty match at {@code noEmptyAt}, as re_replace and re_split do after an empty match there: the
     * thread that made it is dropped, so the match of the next priority, or one further on, is found instead.
     */
    public static long run(Program prog, byte[] s, int len, boolean whole, int begin, int noEmptyAt, Meter meter) {
        int n = prog.n;
        int[] cpc = new int[n];
        int[] cstart = new int[n];
        int[] npc = new int[n];
        int[] nstart = new int[n];
        int[] mark = new int[n];
        // For each jump, how many loops had been entered when it was last followed (see add); walked[n] counts them.
        int[] walked = new int[n + 1];
        int[] stack = new int[2 * n + 1];
        long best = -1;
        boolean matched = false;
        int cn = 0;
        for (int pos = begin; pos <= len; pos++) {
            if (!matched && (!whole || pos == 0)) cn = add(prog, cpc, cstart, cn, 0, pos, pos, len, mark, walked, stack, meter);
            if (cn == 0) {
                if (matched || whole) break;
                continue;
            }
            int nn = 0;
            for (int i = 0; i < cn; i++) {
                int pc = cpc[i];
                meter.elements(1);
                switch (prog.op[pc]) {
                    case MATCH -> {
                        if (whole && pos != len) continue;
                        if (pos == noEmptyAt && cstart[i] == pos) continue;
                        best = ((long) cstart[i] << 32) | pos;
                        matched = true;
                        // The threads after this one have lower priority: drop them.
                        i = cn;
                    }
                    case CHAR -> {
                        if (pos < len && (s[pos] & 0xFF) == prog.x[pc]) {
                            nn = add(prog, npc, nstart, nn, pc + 1, cstart[i], pos + 1, len, mark, walked, stack, meter);
                        }
                    }
                    case ANY -> {
                        if (pos < len && s[pos] != '\n') nn = add(prog, npc, nstart, nn, pc + 1, cstart[i], pos + 1, len, mark, walked, stack, meter);
                    }
                    default -> {
                        int c = pos < len ? s[pos] & 0xFF : -1;
                        if (c >= 0 && (prog.classes[prog.x[pc]][c >> 6] >>> (c & 63) & 1) != 0) {
                            nn = add(prog, npc, nstart, nn, pc + 1, cstart[i], pos + 1, len, mark, walked, stack, meter);
                        }
                    }
                }
            }
            int[] t = cpc;
            cpc = npc;
            npc = t;
            t = cstart;
            cstart = nstart;
            nstart = t;
            cn = nn;
            if (matched && cn == 0) break;
        }
        if (whole) return matched ? 1 : -1;
        return best;
    }

    /**
     * Runs a program compiled for captures on the first {@code len} bytes of {@code s}, as {@link #run} does looking for
     * a match that starts at {@code begin} or after it: the same match, as SAVE instructions only record positions.
     * Returns null for none, or its start, its end, then for each group that captures where it started and ended, -1 and
     * -1 when it took no part; a group repeated holds what its last iteration matched. Each thread costs an element of
     * the meter, and so does each SAVE it passes. The C prelude's al_re_captures runs the same machine.
     */
    public static int[] captures(Program prog, byte[] s, int len, int begin, Meter meter) {
        int n = prog.n;
        int slots = 2 * prog.groups;
        int[] cpc = new int[n];
        int[] cstart = new int[n];
        int[] npc = new int[n];
        int[] nstart = new int[n];
        int[][] ccaps = new int[n][slots];
        int[][] ncaps = new int[n][slots];
        int[] mark = new int[n];
        int[] walked = new int[n + 1];
        int[] stack = new int[2 * n + 1];
        // The slots of the thread on each place of the stack: a thread keeps its place when it goes on alone.
        int[][] scaps = new int[2 * n + 1][slots];
        int[] none = new int[slots];
        java.util.Arrays.fill(none, -1);
        int[] best = null;
        int cn = 0;
        for (int pos = begin; pos <= len; pos++) {
            if (best == null) cn = addCaptures(prog, cpc, cstart, ccaps, cn, 0, pos, none, pos, len, mark, walked, stack, scaps, meter);
            if (cn == 0) {
                if (best != null) break;
                continue;
            }
            int nn = 0;
            for (int i = 0; i < cn; i++) {
                int pc = cpc[i];
                meter.elements(1);
                int next = -1;
                switch (prog.op[pc]) {
                    case MATCH -> {
                        best = new int[2 + slots];
                        best[0] = cstart[i];
                        best[1] = pos;
                        System.arraycopy(ccaps[i], 0, best, 2, slots);
                        // The threads after this one have lower priority: drop them.
                        i = cn;
                    }
                    case CHAR -> {
                        if (pos < len && (s[pos] & 0xFF) == prog.x[pc]) next = pc + 1;
                    }
                    case ANY -> {
                        if (pos < len && s[pos] != '\n') next = pc + 1;
                    }
                    default -> {
                        int c = pos < len ? s[pos] & 0xFF : -1;
                        if (c >= 0 && (prog.classes[prog.x[pc]][c >> 6] >>> (c & 63) & 1) != 0) next = pc + 1;
                    }
                }
                if (next >= 0) {
                    nn = addCaptures(prog, npc, nstart, ncaps, nn, next, cstart[i], ccaps[i], pos + 1, len, mark, walked, stack, scaps,
                        meter);
                }
            }
            int[] t = cpc;
            cpc = npc;
            npc = t;
            t = cstart;
            cstart = nstart;
            nstart = t;
            int[][] tc = ccaps;
            ccaps = ncaps;
            ncaps = tc;
            cn = nn;
            if (best != null && cn == 0) break;
        }
        return best;
    }

    /**
     * {@link #add}, with the capture slots {@code caps} of the thread: a SAVE records {@code pos} in its slot and goes on
     * to the next instruction, taking no mark, so that the same instructions are reached in the same order as by the
     * program without them; each thread added to the list takes the slots of the path that reached it.
     */
    private static int addCaptures(Program prog, int[] lpc, int[] lstart, int[][] lcaps, int ln, int pc0, int start, int[] caps,
                                   int pos, int len, int[] mark, int[] walked, int[] stack, int[][] scaps, Meter meter) {
        int gen = pos + 1;
        int entered = prog.n;
        int slots = caps.length;
        int sp = 0;
        System.arraycopy(caps, 0, scaps[0], 0, slots);
        stack[sp++] = pc0;
        while (sp > 0) {
            int pc = stack[--sp];
            int[] cur = scaps[sp];
            if (prog.op[pc] == SAVE) {
                meter.elements(1);
                cur[prog.x[pc]] = pos;
                stack[sp++] = pc + 1;
                continue;
            }
            if (prog.op[pc] == JMP) {
                if (mark[pc] == gen && walked[pc] == walked[entered]) continue;
                mark[pc] = gen;
                walked[pc] = walked[entered];
                meter.elements(1);
                int to = prog.x[pc];
                stack[sp++] = to < pc && mark[to] == gen ? prog.y[to] : to;
                continue;
            }
            if (mark[pc] == gen) {
                if (loopAt(prog, pc)) {
                    meter.elements(1);
                    stack[sp++] = prog.y[pc];
                }
                continue;
            }
            mark[pc] = gen;
            meter.elements(1);
            switch (prog.op[pc]) {
                case SPLIT -> {
                    if (loopAt(prog, pc)) walked[entered]++;
                    stack[sp++] = prog.y[pc];
                    System.arraycopy(cur, 0, scaps[sp], 0, slots);
                    stack[sp++] = prog.x[pc];
                }
                case BOL -> {
                    if (pos == 0) stack[sp++] = pc + 1;
                }
                case EOL -> {
                    if (pos == len) stack[sp++] = pc + 1;
                }
                default -> {
                    lpc[ln] = pc;
                    lstart[ln] = start;
                    System.arraycopy(cur, 0, lcaps[ln], 0, slots);
                    ln++;
                }
            }
        }
        return ln;
    }

    /**
     * Adds the thread at {@code pc} that started at {@code start} to the list of position {@code pos}, following jumps,
     * splits (the first branch first) and anchors, and leaving a loop whose iteration matched the empty text; returns
     * the list's new length. Each split, anchor and consuming instruction is taken at most once per position. A jump
     * is followed again once a loop has been entered at this position since it last was ({@code walked[pc]} against
     * the count in {@code walked[n]}), as only then can it lead somewhere new: out of that loop.
     */
    private static int add(Program prog, int[] lpc, int[] lstart, int ln, int pc0, int start, int pos, int len, int[] mark,
                           int[] walked, int[] stack, Meter meter) {
        int gen = pos + 1;
        int entered = prog.n;
        int sp = 0;
        stack[sp++] = pc0;
        while (sp > 0) {
            int pc = stack[--sp];
            if (prog.op[pc] == JMP) {
                // A jump back is the end of an iteration of x*. If its loop was already entered at this position,
                // this iteration matched the empty text: as in Perl, the loop ends here, so the thread goes on after
                // it, at the priority it has now, rather than dying (when the loop was entered by an earlier thread,
                // what follows it is already on the list, and this adds nothing). A thread that consumed the last
                // byte of an iteration went through the jumps at the end of the group on its way to the next
                // iteration, and that iteration, if empty, must get through them again to end the loop, so a jump is
                // followed again after a loop is entered: (|a)+ and (|a|b)+ after "a" end there, as in Perl. A jump
                // takes the place of the one it jumps from on the stack, so the stack still holds at most 2n + 1.
                if (mark[pc] == gen && walked[pc] == walked[entered]) continue;
                mark[pc] = gen;
                walked[pc] = walked[entered];
                meter.elements(1);
                int to = prog.x[pc];
                stack[sp++] = to < pc && mark[to] == gen ? prog.y[to] : to;
                continue;
            }
            if (mark[pc] == gen) {
                // A loop already entered at this position, reached again from in front: what its iterations
                // reach is already on the list, so the thread goes on after it, as Perl's would once an
                // iteration matched the empty text; in "ab", (a*|b)* finds (0, 1).
                if (loopAt(prog, pc)) {
                    meter.elements(1);
                    stack[sp++] = prog.y[pc];
                }
                continue;
            }
            mark[pc] = gen;
            meter.elements(1);
            switch (prog.op[pc]) {
                case SPLIT -> {
                    if (loopAt(prog, pc)) walked[entered]++;
                    // The second branch waits under the first, which is followed first.
                    stack[sp++] = prog.y[pc];
                    stack[sp++] = prog.x[pc];
                }
                case BOL -> {
                    if (pos == 0) stack[sp++] = pc + 1;
                }
                case EOL -> {
                    if (pos == len) stack[sp++] = pc + 1;
                }
                default -> {
                    lpc[ln] = pc;
                    lstart[ln] = start;
                    ln++;
                }
            }
        }
        return ln;
    }

    /** Whether the instruction at pc is the split of a loop x*: the jump just before where it leaves goes back to it. */
    private static boolean loopAt(Program prog, int pc) {
        if (prog.op[pc] != SPLIT) return false;
        int back = prog.y[pc] - 1;
        return back > pc && prog.op[back] == JMP && prog.x[back] == pc;
    }
}
