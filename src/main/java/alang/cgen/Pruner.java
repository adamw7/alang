package alang.cgen;

import java.util.*;

/**
 * Leaves out of a generated C file each function, type, table and macro that nothing in the program reaches: most of the
 * prelude, for most programs, and the functions a program declares or imports but never calls.
 *
 * <p>It splits the file into its top-level items and keeps those reached, by the names they mention, from the ones that are
 * always kept: directives other than the definition of a macro of ours, and whatever does not define a name of ours
 * ({@code al_} or {@code AL_}), such as {@code main}. A name defined more than once (a prototype and its function, or a
 * function per platform in an {@code #if}) keeps every definition. So an item is kept if in doubt, and one left out by
 * mistake could only be a name the C compiler does not find, never a program that behaves differently.
 */
final class Pruner {
    /** A top-level item, with the comments and blank lines before it. */
    private static final class Item {
        final int start;
        int end;
        /** Whether this is the comment that opens a section, kept with the first item kept after it. */
        boolean section;
        /** The names of ours that it defines; none for an item that is always kept. */
        final Set<String> defines = new LinkedHashSet<>();
        /** The names of ours that it mentions, its own among them. */
        final Set<String> mentions = new LinkedHashSet<>();
        /** Whether it is a typedef of a char array, the C99 way to assert: kept with what it mentions. */
        boolean assertion;
        boolean kept;

        Item(int start) {
            this.start = start;
        }
    }

    private final String c;
    private int pos;
    private final List<Item> items = new ArrayList<>();

    private Pruner(String c) {
        this.c = c;
    }

    static String prune(String c) {
        return new Pruner(c).run();
    }

    private String run() {
        while (pos < c.length()) items.add(next());
        Map<String, List<Item>> byName = new HashMap<>();
        for (Item it : items) for (String name : it.defines) byName.computeIfAbsent(name, n -> new ArrayList<>()).add(it);
        Deque<Item> reached = new ArrayDeque<>();
        for (Item it : items) if (it.defines.isEmpty() && !it.section) keep(it, reached);
        close(reached, byName);
        for (Item it : items) {
            if (it.assertion && it.mentions.stream().filter(n -> !it.defines.contains(n))
                    .allMatch(n -> byName.getOrDefault(n, List.of()).stream().allMatch(d -> d.kept))) {
                keep(it, reached);
            }
        }
        close(reached, byName);
        StringBuilder sb = new StringBuilder();
        Item section = null;
        for (Item it : items) {
            if (it.section) {
                section = it;
            } else if (it.kept) {
                if (section != null) sb.append(c, section.start, section.end);
                section = null;
                sb.append(c, it.start, it.end);
            }
        }
        return sb.toString();
    }

    private static void keep(Item it, Deque<Item> reached) {
        if (it.kept) return;
        it.kept = true;
        reached.add(it);
    }

    private static void close(Deque<Item> reached, Map<String, List<Item>> byName) {
        while (!reached.isEmpty()) {
            for (String name : reached.remove().mentions) {
                for (Item d : byName.getOrDefault(name, List.of())) keep(d, reached);
            }
        }
    }

    // =================================================================== splitting

    private Item next() {
        Item it = new Item(pos);
        for (;;) {
            while (pos < c.length() && Character.isWhitespace(c.charAt(pos))) pos++;
            if (!c.startsWith("/*", pos)) break;
            boolean section = c.startsWith("/* -----", pos);
            if (section && !c.substring(it.start, pos).isBlank()) {
                // The comments before a section belong to the one it ends.
                it.end = pos;
                return it;
            }
            skipComment();
            if (section) {
                endLine();
                it.section = true;
                it.end = pos;
                return it;
            }
        }
        if (pos < c.length()) {
            if (c.charAt(pos) == '#') directive(it);
            else declaration(it);
            endLine();
        }
        it.end = pos;
        return it;
    }

    /** To the next line, if nothing but blanks is left of this one. */
    private void endLine() {
        while (pos < c.length() && c.charAt(pos) == ' ') pos++;
        if (pos < c.length() && c.charAt(pos) == '\n') pos++;
    }

    private void skipComment() {
        int end = c.indexOf("*/", pos + 2);
        pos = end < 0 ? c.length() : end + 2;
    }

    /** One line: no directive of the generated C goes on to the next. */
    private void directive(Item it) {
        boolean define = c.startsWith("#define", pos);
        boolean first = true;
        while (pos < c.length() && c.charAt(pos) != '\n') {
            if (!mention(it)) continue;
            if (define && first) it.defines.addAll(it.mentions);
            first = false;
        }
    }

    /**
     * A function, up to its closing brace, or anything else, up to its semicolon. It defines the name before the first
     * {@code (}, {@code [}, {@code =} or {@code ;} outside of braces; an enum without a name, its constants.
     */
    private void declaration(Item it) {
        int from = pos;
        boolean type = c.startsWith("typedef", pos) || c.startsWith("__extension__ typedef", pos);
        boolean enumeration = c.startsWith("enum {", pos);
        boolean aggregate = type || enumeration || c.startsWith("struct", pos) || c.startsWith("union", pos);
        int depth = 0;
        boolean named = false;
        String last = "";
        while (pos < c.length()) {
            char ch = c.charAt(pos);
            if (identifierStart(ch)) {
                int start = pos;
                mention(it);
                if (depth == 0) last = c.substring(start, pos);
                continue;
            }
            if (depth == 0 && !named && (ch == '(' || ch == '[' || ch == '=' || ch == ';')) {
                named = true;
                if (ours(last)) it.defines.add(last);
                if (ch == '=') aggregate = true;
                if (type && ch == '[' && c.startsWith("typedef char ", from)) it.assertion = true;
            } else if (depth == 0 && ch == '=') {
                aggregate = true;
            }
            if (ch == '{') depth++;
            if (ch == '}') depth--;
            mention(it);
            if (depth == 0 && (ch == ';' || ch == '}' && !aggregate)) break;
        }
        if (enumeration) it.defines.addAll(it.mentions);
    }

    /**
     * Goes past one token (a name, a number, a comment, a literal or a character), noting a name of ours; whether it was
     * a name of any kind other than a directive's own first word.
     */
    private boolean mention(Item it) {
        char ch = c.charAt(pos);
        if (identifierStart(ch) || Character.isDigit(ch)) {
            int start = pos;
            while (pos < c.length() && (identifierStart(c.charAt(pos)) || Character.isDigit(c.charAt(pos)))) pos++;
            String name = c.substring(start, pos);
            if (ours(name)) it.mentions.add(name);
            return identifierStart(ch) && c.charAt(start == 0 ? 0 : start - 1) != '#';
        }
        if (c.startsWith("/*", pos)) {
            skipComment();
        } else if (ch == '"' || ch == '\'') {
            pos++;
            while (pos < c.length() && c.charAt(pos) != ch) pos += c.charAt(pos) == '\\' ? 2 : 1;
            pos++;
        } else {
            pos++;
        }
        return false;
    }

    private static boolean identifierStart(char ch) {
        return ch == '_' || ch >= 'a' && ch <= 'z' || ch >= 'A' && ch <= 'Z';
    }

    private static boolean ours(String name) {
        return name.startsWith("al_") || name.startsWith("AL_");
    }
}
