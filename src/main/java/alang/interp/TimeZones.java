package alang.interp;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * IANA time zones, for utc_offset, from_local and format_datetime(t, zone): the table that tools/TimeZones.java wrote
 * into the C backend's tz.c, read from there so that both backends have the same data, and the steps of the C
 * functions there, which are those of java.time.zone.ZoneRules. The table is read when first used.
 */
public final class TimeZones {
    private TimeZones() {}

    /** The table, read from tz.c: the zone of each name, the offsets, where each zone starts in the digits, and the digits. */
    private static final class Table {
        static final String VERSION;
        static final String[] NAMES;
        static final int[] ZONES;
        static final int[] OFFSETS;
        static final int[] STARTS;
        static final String DIGITS;

        static {
            String c;
            try (InputStream in = TimeZones.class.getResourceAsStream("/alang/cgen/tz.c")) {
                c = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            Matcher v = Pattern.compile("#define AL_TZ_VERSION \"([^\"]+)\"").matcher(c);
            VERSION = v.find() ? v.group(1) : "?";
            List<String> names = new ArrayList<>();
            List<Integer> zones = new ArrayList<>();
            Matcher n = Pattern.compile("\\{\"([^\"]+)\", (\\d+)\\}").matcher(block(c, "al_tz_names"));
            while (n.find()) {
                names.add(n.group(1));
                zones.add(Integer.parseInt(n.group(2)));
            }
            NAMES = names.toArray(new String[0]);
            ZONES = zones.stream().mapToInt(Integer::intValue).toArray();
            OFFSETS = numbers(block(c, "al_tz_offsets"));
            STARTS = numbers(block(c, "al_tz_starts"));
            StringBuilder d = new StringBuilder();
            Matcher s = Pattern.compile("\"([A-Za-z0-9+/]*)\"").matcher(block(c, "al_tz_chunks"));
            while (s.find()) d.append(s.group(1));
            DIGITS = d.toString();
        }

        /** The body of the function of the generated region named fn. */
        static String block(String c, String fn) {
            int a = c.indexOf(" *" + fn + "(");
            if (a < 0) a = c.indexOf(" " + fn + "(");
            int b = c.indexOf("\n}\n", a);
            return c.substring(c.indexOf("{", c.indexOf(")", a)) + 1, b);
        }

        static int[] numbers(String body) {
            String list = body.substring(body.indexOf('{') + 1, body.indexOf('}'));
            return Arrays.stream(list.split(",")).map(String::trim).filter(x -> !x.isEmpty()).mapToInt(Integer::parseInt).toArray();
        }
    }

    /** The version of the tzdb the table comes from, such as 2026f. */
    public static String version() {
        return Table.VERSION;
    }

    /** The names of all zones, sorted. */
    public static List<String> names() {
        return List.of(Table.NAMES);
    }

    /** The zone named by the first {@code n} bytes of {@code s}, or -1 if there is none. */
    public static int find(byte[] s, int n) {
        int lo = 0;
        int hi = Table.NAMES.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            byte[] name = Table.NAMES[mid].getBytes(StandardCharsets.US_ASCII);
            int cmp = Arrays.compareUnsigned(s, 0, n, name, 0, name.length);
            if (cmp == 0) return Table.ZONES[mid];
            if (cmp < 0) {
                hi = mid;
            } else {
                lo = mid + 1;
            }
        }
        return -1;
    }

    /** The zone named name, or -1. */
    public static int find(String name) {
        byte[] b = name.getBytes(StandardCharsets.UTF_8);
        return find(b, b.length);
    }

    /** A reader of the digits of the table, from where zone z starts. */
    private static final class Reader {
        int pos;

        Reader(int z) {
            pos = Table.STARTS[z];
        }

        long next() {
            long v = 0;
            int shift = 0;
            int d;
            do {
                int c = Table.DIGITS.charAt(pos++);
                d = c >= 'a' ? c - 'a' + 26 : c >= 'A' ? c - 'A' : c >= '0' ? c - '0' + 52 : c == '+' ? 62 : 63;
                v |= (long) (d & 31) << shift;
                shift += 5;
            } while ((d & 32) != 0);
            return v;
        }

        long signed() {
            long v = next();
            return (v & 1) != 0 ? -(v >>> 1) - 1 : v >>> 1;
        }

        int offset() {
            return Table.OFFSETS[(int) next()];
        }
    }

    /** The number of transitions and rules of zone z: what finding an offset in it reads, for the meter. */
    public static int size(int z) {
        Reader r = new Reader(z);
        r.next();
        long n = r.next();
        for (long i = 0; i < n; i++) {
            r.next();
            r.next();
        }
        return (int) n + (n == 0 ? 0 : (int) r.next());
    }

    /**
     * The offset in seconds east of UTC of zone z at t, seconds since 1970-01-01T00:00:00Z: before its first
     * transition the first offset, up to its last the offset after the last transition at t or before it, and after
     * it the offset the zone's rules give in the year of t, as ZoneRules.getOffset finds it. As al_tz_offset.
     */
    public static long offset(int z, long t) {
        Reader r = new Reader(z);
        long wall = r.offset();
        long n = r.next();
        long at = 0;
        for (long i = 0; i < n; i++) {
            long v = r.signed();
            long off = r.offset();
            at += (v & 1) != 0 ? (v - 1) / 2 : v / 2 * 60;
            if (t >= at) wall = off;
        }
        if (n == 0 || t <= at) return wall;
        int k = (int) r.next();
        if (k == 0) return wall;
        long[][] rules = new long[k][8];
        for (int i = 0; i < k; i++) {
            long[] u = rules[i];
            u[0] = r.next();
            u[1] = r.signed();
            u[2] = r.next();
            u[3] = r.next();
            u[4] = r.next();
            u[5] = r.offset();
            u[6] = r.offset();
            u[7] = r.offset();
        }
        long y = year(Math.floorDiv(t + wall, 86400));
        for (long[] u : rules) {
            if (t < ruleAt(u, y)) return u[6];
        }
        return rules[k - 1][7];
    }

    /**
     * The instant at which the wall clock of zone z reads local, seconds since 1970-01-01T00:00 on it, as
     * ZonedDateTime.ofLocal finds it: in an overlap, when the clock is set back and reads local twice, the first; in a
     * gap, when it is set forward past local, local on the offset before the gap, so as much later as the gap is long.
     * No two transitions are within four days of each other, so the offsets two days before and two days after are
     * all that can hold. As al_tz_from_local.
     */
    public static long fromLocal(int z, long local) {
        long o1 = offset(z, local - 172800);
        long o2 = offset(z, local + 172800);
        if (offset(z, local - o1) == o1) return local - o1;
        if (offset(z, local - o2) == o2) return local - o2;
        return local - o1;
    }

    /** The instant of the transition rule u (month, day of month, day of week, second, definition, offsets) in year y. */
    private static long ruleAt(long[] u, long y) {
        long day;
        if (u[1] < 0) {
            day = days(y + u[0] / 12, u[0] % 12 + 1, 1) + u[1];
            long wd = Math.floorMod(day + 3, 7) + 1;
            if (u[2] != 0) day -= Math.floorMod(wd - u[2], 7);
        } else {
            day = days(y, u[0], u[1]);
            long wd = Math.floorMod(day + 3, 7) + 1;
            if (u[2] != 0) day += Math.floorMod(u[2] - wd, 7);
        }
        long local = day * 86400 + u[3];
        return u[4] == 0 ? local : u[4] == 2 ? local - u[5] : local - u[6];
    }

    /** The days from 1970-01-01 to a date of the proleptic Gregorian calendar. */
    static long days(long y, long m, long d) {
        y -= m <= 2 ? 1 : 0;
        long era = Math.floorDiv(y, 400);
        long yoe = y - era * 400;
        long doy = (153 * (m + (m > 2 ? -3 : 9)) + 2) / 5 + d - 1;
        long doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
        return era * 146097 + doe - 719468;
    }

    /** The year of the day z, counted from 1970-01-01. */
    static long year(long z) {
        z += 719468;
        long era = Math.floorDiv(z, 146097);
        long doe = z - era * 146097;
        long yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
        long doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
        long mp = (5 * doy + 2) / 153;
        return yoe + era * 400 + (mp >= 10 ? 1 : 0);
    }
}
