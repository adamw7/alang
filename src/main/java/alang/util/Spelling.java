package alang.util;

import java.util.Collection;
import java.util.Locale;
import java.util.TreeSet;

/** Suggestions for a misspelled name: the known name nearest to what was typed. */
public final class Spelling {
    private Spelling() {}

    /**
     * The candidate nearest to {@code typed}, ignoring case, if it is near enough to be what was meant for a word of
     * {@code length} characters: 1 edit up to 3 characters, 2 up to 6, 3 beyond.
     */
    public static String closest(String typed, Collection<String> candidates, int length) {
        String best = null;
        int bestD = Integer.MAX_VALUE;
        // Sorted so that a tie always resolves the same way, independent of map iteration order.
        for (String c : new TreeSet<>(candidates)) {
            int d = editDistance(typed.toLowerCase(Locale.ROOT), c.toLowerCase(Locale.ROOT));
            if (d < bestD) {
                bestD = d;
                best = c;
            }
        }
        return best != null && bestD <= (length <= 3 ? 1 : length <= 6 ? 2 : 3) ? best : null;
    }

    /** Optimal string alignment distance: Levenshtein, plus a swap of two neighbours as one edit. */
    private static int editDistance(String a, String b) {
        int[][] d = new int[a.length() + 1][b.length() + 1];
        for (int i = 0; i <= a.length(); i++) d[i][0] = i;
        for (int j = 0; j <= b.length(); j++) d[0][j] = j;
        for (int i = 1; i <= a.length(); i++) {
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                d[i][j] = Math.min(Math.min(d[i - 1][j] + 1, d[i][j - 1] + 1), d[i - 1][j - 1] + cost);
                if (i > 1 && j > 1 && a.charAt(i - 1) == b.charAt(j - 2) && a.charAt(i - 2) == b.charAt(j - 1)) {
                    d[i][j] = Math.min(d[i][j], d[i - 2][j - 2] + 1);
                }
            }
        }
        return d[a.length()][b.length()];
    }
}
