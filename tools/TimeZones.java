import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneOffsetTransitionRule;
import java.time.zone.ZoneRules;
import java.time.zone.ZoneRulesProvider;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Writes the time zone table of utc_offset, from_local and format_datetime(t, zone): the generated region of
 * src/main/resources/alang/cgen/tz.c, which the C backend appends to a program that uses them and the interpreter's
 * TimeZones class reads, so that both have the same data. It comes from the tzdb of the JDK that runs this, and holds
 * for each zone what java.time.zone.ZoneRules holds: the offset before the first transition, each transition and the
 * offset after it, and the rules that make the transitions of the years after the last. Run it from the root of the
 * repository, on JDK 25 or later: java tools/TimeZones.java
 *
 * <p>The data is a stream of numbers, each written in 6-bit digits (the Base64 alphabet), 5 bits of the number and a
 * bit that says another digit follows. For each zone: its first offset; the number of transitions, and for each the
 * seconds since the last (since 1970 for the first), zigzag, as minutes times 2 when it is a whole number of minutes and
 * as seconds times 2 plus 1 otherwise, then its offset after; the number of rules, and for each its month, day of the
 * month (zigzag), day of the week (0 for none, 1 Monday to 7 Sunday), second of the day (86400 for the end of the
 * day), time definition (0 UTC, 1 wall, 2 standard) and standard offset, offset before and offset after. An offset is
 * written as its index in the table of offsets.
 */
public class TimeZones {
    static final int CHUNK = 4000;
    static final String DIGITS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

    public static void main(String[] args) throws IOException {
        String version = ZoneRulesProvider.getVersions("UTC").lastEntry().getKey();
        TreeSet<String> ids = new TreeSet<>(ZoneId.getAvailableZoneIds());
        Map<ZoneRules, Integer> zones = new LinkedHashMap<>();
        TreeMap<String, Integer> names = new TreeMap<>();
        for (String id : ids) {
            ZoneRules r = ZoneId.of(id).getRules();
            Integer k = zones.get(r);
            if (k == null) {
                k = zones.size();
                zones.put(r, k);
            }
            names.put(id, k);
        }
        TreeSet<Integer> offsetSet = new TreeSet<>();
        for (ZoneRules r : zones.keySet()) {
            offsetSet.add(r.getOffset(java.time.Instant.MIN).getTotalSeconds());
            for (ZoneOffsetTransition t : r.getTransitions()) offsetSet.add(t.getOffsetAfter().getTotalSeconds());
            for (ZoneOffsetTransitionRule t : r.getTransitionRules()) {
                offsetSet.add(t.getStandardOffset().getTotalSeconds());
                offsetSet.add(t.getOffsetBefore().getTotalSeconds());
                offsetSet.add(t.getOffsetAfter().getTotalSeconds());
            }
        }
        List<Integer> offsets = new ArrayList<>(offsetSet);
        StringBuilder data = new StringBuilder();
        List<Integer> starts = new ArrayList<>();
        for (ZoneRules r : zones.keySet()) {
            starts.add(data.length());
            List<ZoneOffsetTransition> ts = r.getTransitions();
            // from_local looks for at most one transition in the four days around a time: they must be further apart.
            for (int i = 1; i < ts.size(); i++) {
                if (ts.get(i).toEpochSecond() - ts.get(i - 1).toEpochSecond() < 5 * 86400) {
                    throw new IllegalStateException("transitions less than five days apart: " + ts.get(i));
                }
            }
            if (ts.isEmpty() && !r.getTransitionRules().isEmpty()) throw new IllegalStateException("rules without transitions");
            put(data, offsets.indexOf(r.getOffset(java.time.Instant.MIN).getTotalSeconds()));
            put(data, ts.size());
            long prev = 0;
            for (ZoneOffsetTransition t : ts) {
                long d = t.toEpochSecond() - prev;
                prev = t.toEpochSecond();
                put(data, zigzag(d % 60 == 0 ? d / 60 * 2 : d * 2 + 1));
                put(data, offsets.indexOf(t.getOffsetAfter().getTotalSeconds()));
            }
            List<ZoneOffsetTransitionRule> rules = r.getTransitionRules();
            put(data, rules.size());
            for (ZoneOffsetTransitionRule t : rules) {
                put(data, t.getMonth().getValue());
                put(data, zigzag(t.getDayOfMonthIndicator()));
                put(data, t.getDayOfWeek() == null ? 0 : t.getDayOfWeek().getValue());
                put(data, t.getLocalTime().toSecondOfDay() + (t.isMidnightEndOfDay() ? 86400 : 0));
                put(data, t.getTimeDefinition().ordinal());
                put(data, offsets.indexOf(t.getStandardOffset().getTotalSeconds()));
                put(data, offsets.indexOf(t.getOffsetBefore().getTotalSeconds()));
                put(data, offsets.indexOf(t.getOffsetAfter().getTotalSeconds()));
            }
        }
        if (ZoneOffsetTransitionRule.TimeDefinition.UTC.ordinal() != 0 || ZoneOffsetTransitionRule.TimeDefinition.WALL.ordinal() != 1) {
            throw new IllegalStateException("time definitions changed order");
        }

        StringBuilder c = new StringBuilder();
        c.append("/* BEGIN GENERATED by tools/TimeZones.java */\n");
        c.append("#define AL_TZ_VERSION \"").append(version).append("\"\n");
        c.append("#define AL_TZ_CHUNK ").append(CHUNK).append("\n\n");
        c.append("/* Each zone name and the number of its zone, sorted by name. */\n");
        c.append("static const al_tz_name *al_tz_names(uint32_t *n) {\n    static const al_tz_name t[] = {\n");
        for (var e : names.entrySet()) c.append("        {\"").append(e.getKey()).append("\", ").append(e.getValue()).append("},\n");
        c.append("    };\n    *n = ").append(names.size()).append(";\n    return t;\n}\n\n");
        c.append("/* The offsets, in seconds east of UTC. */\n");
        c.append("static const int32_t *al_tz_offsets(void) {\n    static const int32_t t[] = {");
        numbers(c, offsets);
        c.append("};\n    return t;\n}\n\n");
        c.append("/* Where the data of each zone starts. */\n");
        c.append("static const uint32_t *al_tz_starts(void) {\n    static const uint32_t t[] = {");
        numbers(c, starts);
        c.append("};\n    return t;\n}\n\n");
        c.append("/* The data, in pieces of AL_TZ_CHUNK digits. */\n");
        c.append("static const char *const *al_tz_chunks(void) {\n    static const char *const t[] = {\n");
        for (int i = 0; i < data.length(); i += CHUNK) {
            String piece = data.substring(i, Math.min(data.length(), i + CHUNK));
            c.append("        \"");
            for (int j = 0; j < piece.length(); j += 100) {
                if (j > 0) c.append("\"\n        \"");
                c.append(piece, j, Math.min(piece.length(), j + 100));
            }
            c.append("\",\n");
        }
        c.append("    };\n    return t;\n}\n");
        c.append("/* END GENERATED */\n");

        Path p = Path.of("src/main/resources/alang/cgen/tz.c");
        String s = Files.readString(p, StandardCharsets.UTF_8);
        int a = s.indexOf("/* BEGIN GENERATED by tools/TimeZones.java */\n");
        int b = s.indexOf("/* END GENERATED */\n");
        if (a < 0 || b < 0) throw new IllegalStateException("no generated region in " + p);
        Files.writeString(p, s.substring(0, a) + c + s.substring(b + "/* END GENERATED */\n".length()), StandardCharsets.UTF_8);
        System.out.println("wrote " + p + ": tzdata " + version + ", " + names.size() + " names, " + zones.size() + " zones, "
            + data.length() + " digits");
    }

    static long zigzag(long v) {
        return (v << 1) ^ (v >> 63);
    }

    static void put(StringBuilder out, long v) {
        if (v < 0) throw new IllegalStateException("negative " + v);
        do {
            int d = (int) (v & 31);
            v >>>= 5;
            if (v != 0) d |= 32;
            out.append(DIGITS.charAt(d));
        } while (v != 0);
    }

    static void numbers(StringBuilder c, List<Integer> xs) {
        for (int i = 0; i < xs.size(); i++) {
            c.append(i % 12 == 0 ? "\n        " : " ").append(xs.get(i)).append(',');
        }
        c.append("\n    ");
    }
}
