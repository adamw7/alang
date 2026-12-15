package alang.interp;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import alang.Harness;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;
import java.time.zone.ZoneRulesProvider;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.Timeout;

/**
 * The time zone table and the steps that read it give what java.time gives, for every zone, at every transition and
 * on either side of it, and at times spread over the years 1 to 9999; and the C functions of tz.c give what the
 * interpreter gives.
 */
class TimeZonesTest {

    /** xorshift64*: the tests' generators must be seeded explicitly (TestConventionsArchitectureTest). */
    private long state = 0x2545F4914F6CDD1DL;

    private long next(long bound) {
        state ^= state >>> 12;
        state ^= state << 25;
        state ^= state >>> 27;
        return Long.remainderUnsigned(state * 0x2545F4914F6CDD1DL, bound);
    }

    private static final long MIN = -62135596800L; // 0001-01-01T00:00:00Z
    private static final long MAX = 253402300799L; // 9999-12-31T23:59:59Z

    /** Times to try in a zone: around each transition, around those its rules make up to 2100, and spread over all years. */
    private List<Long> times(ZoneRules rules) {
        List<Long> out = new ArrayList<>();
        for (ZoneOffsetTransition t : rules.getTransitions()) {
            for (long d : new long[] {-86400, -3601, -1, 0, 1, 3599, 86400}) out.add(t.toEpochSecond() + d);
        }
        ZoneOffsetTransition t = rules.nextTransition(Instant.ofEpochSecond(4_000_000_000L));
        while (t != null && t.toEpochSecond() < 4_200_000_000L) {
            for (long d : new long[] {-1, 0, 1, 1800}) out.add(t.toEpochSecond() + d);
            t = rules.nextTransition(t.getInstant());
        }
        for (int i = 0; i < 60; i++) out.add(MIN + next(MAX - MIN));
        out.add(MIN);
        out.add(MAX);
        return out;
    }

    @Test
    void the_table_is_the_tzdb_of_this_jdk() {
        assertEquals(ZoneRulesProvider.getVersions("UTC").lastEntry().getKey(), TimeZones.version(),
            "run java tools/TimeZones.java on the JDK the build uses");
        assertEquals(new java.util.TreeSet<>(ZoneId.getAvailableZoneIds()).stream().toList(), TimeZones.names());
        assertEquals(-1, TimeZones.find("Mars/Olympus_Mons"));
        assertEquals(-1, TimeZones.find("europe/warsaw"));
        assertTrue(TimeZones.find("Europe/Warsaw") >= 0);
    }

    @Test
    void offsets_are_those_of_java_time() {
        for (String name : TimeZones.names()) {
            ZoneRules rules = ZoneId.of(name).getRules();
            int z = TimeZones.find(name);
            for (long t : times(rules)) {
                assertEquals(rules.getOffset(Instant.ofEpochSecond(t)).getTotalSeconds(), TimeZones.offset(z, t), name + " at " + t);
            }
        }
    }

    /**
     * Every zone at many local times, against java.time: 3.5 s here, most of the 6 to 9 s this class takes on a macOS
     * runner, and past JUnit's 10 s default on a slow one, so it gets 30 s.
     */
    @Test
    @Timeout(30)
    void local_times_are_found_as_java_time_finds_them() {
        for (String name : TimeZones.names()) {
            ZoneId zone = ZoneId.of(name);
            int z = TimeZones.find(name);
            for (long t : times(zone.getRules())) {
                // The wall clock of each time, and the seconds around it: in gaps and overlaps too.
                long local = t + zone.getRules().getOffset(Instant.ofEpochSecond(t)).getTotalSeconds();
                for (long d : new long[] {-1800, 0, 1800}) {
                    long l = local + d;
                    if (l < MIN + 86400 || l > MAX - 86400) continue;
                    long want = ZonedDateTime.ofLocal(LocalDateTime.ofEpochSecond(l, 0, ZoneOffset.UTC), zone, null).toEpochSecond();
                    assertEquals(want, TimeZones.fromLocal(z, l), name + " at local " + l);
                }
            }
        }
    }

    /**
     * Compiling tz.c with -O2 takes most of 10 s on a Windows runner, past the default limit of a test method
     * (junit-platform.properties), so this test gets the limit of its waits for the compiler and the program.
     */
    @TestFactory
    Stream<DynamicTest> the_c_functions_give_the_same() {
        return Stream.of(Harness.dynamicTest("tz.c", Duration.ofSeconds(180), this::compareWithC));
    }

    private void compareWithC() throws Exception {
        assumeTrue(available("cc"), "no C compiler");
        List<long[]> cases = new ArrayList<>();
        for (String name : TimeZones.names()) {
            int z = TimeZones.find(name);
            List<Long> ts = times(ZoneId.of(name).getRules());
            for (int i = 0; i < 40; i++) cases.add(new long[] {z, ts.get((int) next(ts.size()))});
        }
        StringBuilder c = new StringBuilder(resource("prelude.c")).append(resource("tz.c")).append("#include <stdio.h>\n");
        c.append("static const int64_t cases[][2] = {\n");
        for (long[] k : cases) c.append("    {").append(k[0]).append(", INT64_C(").append(k[1]).append(")},\n");
        c.append("};\nint main(void) {\n    size_t i;\n    for (i = 0; i < sizeof cases / sizeof cases[0]; i++) {\n");
        c.append("        printf(\"%lld %lld %d\\n\", (long long)al_tz_offset((int)cases[i][0], cases[i][1]),\n");
        c.append("            (long long)al_tz_from_local((int)cases[i][0], cases[i][1]),\n");
        c.append("            al_tz_find((const uint8_t *)\"Europe/Warsaw\", 13));\n    }\n    return 0;\n}\n");
        Path dir = Files.createTempDirectory("tz");
        Files.writeString(dir.resolve("tz.c"), c);
        Process cc = new ProcessBuilder("cc", "-std=c99", "-pedantic", "-Wall", "-Wextra", "-Werror", "-Wno-unused-function", "-O2",
            "tz.c", "-o", "tz").directory(dir.toFile()).redirectErrorStream(true).start();
        String ccOut = new String(cc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(cc.waitFor(120, TimeUnit.SECONDS) && cc.exitValue() == 0, ccOut);
        Process run = new ProcessBuilder(dir.resolve("tz").toString()).start();
        String[] lines = new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8).split("\r?\n");
        assertTrue(run.waitFor(60, TimeUnit.SECONDS));
        assertEquals(cases.size(), lines.length);
        for (int i = 0; i < cases.size(); i++) {
            long[] k = cases.get(i);
            int z = (int) k[0];
            assertEquals(TimeZones.offset(z, k[1]) + " " + TimeZones.fromLocal(z, k[1]) + " " + TimeZones.find("Europe/Warsaw"), lines[i],
                "zone " + z + " at " + k[1]);
        }
    }

    private static String resource(String name) throws IOException {
        try (InputStream in = TimeZones.class.getResourceAsStream("/alang/cgen/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static boolean available(String cmd) {
        try {
            Process p = new ProcessBuilder(cmd, "--version").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }
}
