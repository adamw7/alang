package alang.interp;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

/**
 * The standard library for what tools check and build: IP addresses and networks (is_ip, is_public_ip,
 * cidr_contains), SHA-1 and SHA-512 and their HMACs, Base32 and one-time passwords (totp), UUIDs (is_uuid, uuid_v5),
 * glob patterns (glob_match), the edit distance and durations (parse_duration, format_duration, format_time). The C
 * prelude does the same, byte for byte, in its functions of the same names.
 */
public final class Toolkit {
    private Toolkit() {}

    // ------------------------------------------------------------------------------------------------- IP addresses

    private static boolean digit(int c) {
        return c >= '0' && c <= '9';
    }

    private static int hexValue(int c) {
        return digit(c) ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 : c >= 'A' && c <= 'F' ? c - 'A' + 10 : -1;
    }

    /** The IPv4 address in b[from..to]: four decimal numbers 0 to 255, no 0 before another digit; or null. */
    private static byte[] ipv4(byte[] b, int from, int to) {
        byte[] out = new byte[4];
        int i = from;
        for (int part = 0; part < 4; part++) {
            if (part > 0) {
                if (i >= to || b[i] != '.') return null;
                i++;
            }
            int start = i;
            int v = 0;
            while (i < to && digit(b[i]) && i - start < 3) v = v * 10 + (b[i++] - '0');
            if (i == start || v > 255 || (i - start > 1 && b[start] == '0')) return null;
            out[part] = (byte) v;
        }
        return i == to ? out : null;
    }

    /** The IPv6 address in b[from..to], as RFC 4291 writes it; or null. */
    private static byte[] ipv6(byte[] b, int from, int to) {
        byte[] out = new byte[16];
        int k = 0;
        int gap = -1;
        int i = from;
        if (i == to) return null;
        if (b[i] == ':') {
            if (to - i < 2 || b[i + 1] != ':') return null;
            gap = 0;
            i += 2;
        }
        while (i < to) {
            if (k == 16) return null;
            int start = i;
            int v = 0;
            while (i < to && hexValue(b[i]) >= 0 && i - start < 5) v = v * 16 + hexValue(b[i++]);
            if (i < to && b[i] == '.') {
                if (k > 12) return null;
                byte[] four = ipv4(b, start, to);
                if (four == null) return null;
                System.arraycopy(four, 0, out, k, 4);
                k += 4;
                break;
            }
            if (i == start || i - start > 4) return null;
            out[k++] = (byte) (v >> 8);
            out[k++] = (byte) v;
            if (i == to) break;
            if (b[i] != ':') return null;
            i++;
            if (i < to && b[i] == ':') {
                if (gap >= 0) return null;
                gap = k;
                i++;
            } else if (i == to) {
                return null;
            }
        }
        if (gap < 0) return k == 16 ? out : null;
        if (k == 16) return null;
        int tail = k - gap;
        System.arraycopy(out, gap, out, 16 - tail, tail);
        Arrays.fill(out, gap, 16 - tail, (byte) 0);
        return out;
    }

    /** The address in b[0..n] as is_ip reads it: 4 bytes for IPv4, 16 for IPv6; or null. */
    static byte[] parseIp(byte[] b, int n) {
        if (n >= 2 && b[0] == '[' && b[n - 1] == ']') return ipv6(b, 1, n - 1);
        for (int i = 0; i < n; i++) if (b[i] == ':') return ipv6(b, 0, n);
        return ipv4(b, 0, n);
    }

    private static boolean publicV4(byte[] a, int at) {
        int a0 = a[at] & 0xff;
        int a1 = a[at + 1] & 0xff;
        int a2 = a[at + 2] & 0xff;
        return !(a0 == 0 || a0 == 10 || a0 == 127 || a0 >= 224
            || a0 == 100 && (a1 & 0xc0) == 64
            || a0 == 169 && a1 == 254
            || a0 == 172 && (a1 & 0xf0) == 16
            || a0 == 192 && a1 == 0 && (a2 == 0 || a2 == 2)
            || a0 == 192 && a1 == 88 && a2 == 99
            || a0 == 192 && a1 == 168
            || a0 == 198 && (a1 & 0xfe) == 18
            || a0 == 198 && a1 == 51 && a2 == 100
            || a0 == 203 && a1 == 0 && a2 == 113);
    }

    /** Whether the 16 bytes of a hold zeros at [from, to). */
    private static boolean zeros(byte[] a, int from, int to) {
        for (int i = from; i < to; i++) if (a[i] != 0) return false;
        return true;
    }

    /** is_public_ip of the bytes b[0..n]. */
    static boolean isPublicIp(byte[] b, int n) {
        byte[] a = parseIp(b, n);
        if (a == null) return false;
        if (a.length == 4) return publicV4(a, 0);
        int a0 = a[0] & 0xff;
        int a1 = a[1] & 0xff;
        int a2 = a[2] & 0xff;
        int a3 = a[3] & 0xff;
        if (zeros(a, 0, 10) && (a[10] & 0xff) == 0xff && (a[11] & 0xff) == 0xff) return publicV4(a, 12);
        if (a0 == 0 && a1 == 0x64 && a2 == 0xff && a3 == 0x9b && zeros(a, 4, 12)) return publicV4(a, 12);
        if ((a0 & 0xe0) != 0x20) return false;
        if (a0 == 0x20 && a1 == 0x01 && (a2 & 0xfe) == 0) return false;
        if (a0 == 0x20 && a1 == 0x01 && a2 == 0x0d && a3 == 0xb8) return false;
        if (a0 == 0x20 && a1 == 0x02) return false;
        return !(a0 == 0x3f && a1 == 0xff && (a2 & 0xf0) == 0);
    }

    /** An address as 16 bytes, an IPv4 one as ::ffff:a.b.c.d. */
    private static byte[] as16(byte[] a) {
        if (a.length == 16) return a;
        byte[] out = new byte[16];
        out[10] = (byte) 0xff;
        out[11] = (byte) 0xff;
        System.arraycopy(a, 0, out, 12, 4);
        return out;
    }

    /** The network in b[0..n], address/length, as 16 bytes and then the length of its prefix among them; or null. */
    public static byte[] parseCidr(byte[] b, int n) {
        int slash = -1;
        for (int i = 0; i < n; i++) if (b[i] == '/') slash = i;
        if (slash < 0 || slash == n - 1 || n - slash - 1 > 3 || (n - slash - 1 > 1 && b[slash + 1] == '0')) return null;
        int len = 0;
        for (int i = slash + 1; i < n; i++) {
            if (!digit(b[i])) return null;
            len = len * 10 + (b[i] - '0');
        }
        if (slash > 0 && b[0] == '[') return null;
        byte[] a = parseIp(b, slash);
        if (a == null || len > a.length * 8) return null;
        byte[] out = Arrays.copyOf(as16(a), 17);
        out[16] = (byte) (a.length == 4 ? 96 + len : len);
        return out;
    }

    /** cidr_contains of the network net (from parseCidr) and the bytes b[0..n]. */
    static boolean cidrContains(byte[] net, byte[] b, int n) {
        byte[] a = parseIp(b, n);
        if (a == null) return false;
        byte[] x = as16(a);
        int bits = net[16] & 0xff;
        for (int i = 0; i < 16 && bits > 0; i++, bits -= 8) {
            int mask = bits >= 8 ? 0xff : (0xff << (8 - bits)) & 0xff;
            if (((x[i] ^ net[i]) & mask) != 0) return false;
        }
        return true;
    }

    // ------------------------------------------------------------------------------------------------- hashes

    private static final byte[] HEX = "0123456789abcdef".getBytes(StandardCharsets.US_ASCII);

    static byte[] hex(byte[] d) {
        byte[] out = new byte[2 * d.length];
        for (int i = 0; i < d.length; i++) {
            out[2 * i] = HEX[(d[i] >> 4) & 15];
            out[2 * i + 1] = HEX[d[i] & 15];
        }
        return out;
    }

    private static MessageDigest digest(String algorithm) {
        try {
            return MessageDigest.getInstance(algorithm);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The digest of in with "SHA-1" or "SHA-512", as raw bytes. */
    static byte[] sha(String algorithm, byte[] in) {
        return digest(algorithm).digest(in);
    }

    /** The HMAC (RFC 2104) of in under key with "SHA-1" or "SHA-512", as raw bytes. */
    static byte[] hmac(String algorithm, byte[] key, byte[] in) {
        MessageDigest md = digest(algorithm);
        int block = algorithm.equals("SHA-512") ? 128 : 64;
        byte[] k = key.length > block ? md.digest(key) : key;
        byte[] ipad = new byte[block];
        byte[] opad = new byte[block];
        for (int i = 0; i < block; i++) {
            byte x = i < k.length ? k[i] : 0;
            ipad[i] = (byte) (x ^ 0x36);
            opad[i] = (byte) (x ^ 0x5c);
        }
        md.update(ipad);
        byte[] inner = md.digest(in);
        md.update(opad);
        return md.digest(inner);
    }

    // ------------------------------------------------------------------------------------------------- Base32

    private static final byte[] B32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".getBytes(StandardCharsets.US_ASCII);

    static byte[] base32Encode(byte[] in) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < in.length; i += 5) {
            int k = Math.min(5, in.length - i);
            long v = 0;
            for (int j = 0; j < 5; j++) v = v << 8 | (j < k ? in[i + j] & 0xff : 0);
            int chars = (8 * k + 4) / 5;
            for (int j = 0; j < 8; j++) out.write(j < chars ? B32[(int) (v >> (35 - 5 * j)) & 31] : '=');
        }
        return out.toByteArray();
    }

    private static int base32Value(int c) {
        return c >= 'A' && c <= 'Z' ? c - 'A' : c >= 'a' && c <= 'z' ? c - 'a' : c >= '2' && c <= '7' ? c - '2' + 26 : -1;
    }

    /** base32_decode of b[0..n], or null. */
    static byte[] base32Decode(byte[] b, int n) {
        int data = n;
        while (data > 0 && b[data - 1] == '=') data--;
        int rem = data % 8;
        if (rem == 1 || rem == 3 || rem == 6) return null;
        if (data < n && (n % 8 != 0 || n - data != (8 - rem) % 8)) return null;
        byte[] out = new byte[data * 5 / 8];
        int w = 0;
        long acc = 0;
        int bits = 0;
        for (int i = 0; i < data; i++) {
            int v = base32Value(b[i] & 0xff);
            if (v < 0) return null;
            acc = acc << 5 | v;
            bits += 5;
            if (bits >= 8) {
                bits -= 8;
                out[w++] = (byte) (acc >> bits);
            }
        }
        return out;
    }

    /** totp of the Base32 key at the time t >= 0, or null if the key is not Base32 text of a byte or more. */
    static byte[] totp(byte[] key, int n, long t) {
        byte[] k = base32Decode(key, n);
        if (k == null || k.length == 0) return null;
        long counter = t / 30;
        byte[] msg = new byte[8];
        for (int i = 0; i < 8; i++) msg[i] = (byte) (counter >> (56 - 8 * i));
        byte[] h = hmac("SHA-1", k, msg);
        int o = h[19] & 15;
        int bin = (h[o] & 0x7f) << 24 | (h[o + 1] & 0xff) << 16 | (h[o + 2] & 0xff) << 8 | (h[o + 3] & 0xff);
        int code = bin % 1000000;
        byte[] out = new byte[6];
        for (int i = 5; i >= 0; i--) {
            out[i] = (byte) ('0' + code % 10);
            code /= 10;
        }
        return out;
    }

    // ------------------------------------------------------------------------------------------------- UUIDs

    /** is_uuid of b[0..n]. */
    public static boolean isUuid(byte[] b, int n) {
        if (n != 36) return false;
        for (int i = 0; i < 36; i++) {
            boolean dash = i == 8 || i == 13 || i == 18 || i == 23;
            if (dash ? b[i] != '-' : hexValue(b[i]) < 0) return false;
        }
        return true;
    }

    /** uuid_v5 of the namespace, a UUID, and the name. */
    static byte[] uuidV5(byte[] ns, byte[] name) {
        MessageDigest md = digest("SHA-1");
        byte[] raw = new byte[16];
        for (int i = 0, k = 0; i < 36; i++) {
            if (ns[i] == '-') continue;
            raw[k / 2] |= (byte) (hexValue(ns[i]) << (k % 2 == 0 ? 4 : 0));
            k++;
        }
        md.update(raw);
        byte[] h = md.digest(name);
        h[6] = (byte) ((h[6] & 0x0f) | 0x50);
        h[8] = (byte) ((h[8] & 0x3f) | 0x80);
        byte[] out = new byte[36];
        for (int i = 0, k = 0; i < 36; i++) {
            if (i == 8 || i == 13 || i == 18 || i == 23) {
                out[i] = '-';
            } else {
                out[i] = HEX[(h[k / 2] >> (k % 2 == 0 ? 4 : 0)) & 15];
                k++;
            }
        }
        return out;
    }

    // ------------------------------------------------------------------------------------------------- glob patterns

    /** The most bytes a glob pattern may have. */
    public static final int GLOB_MAX = 256;

    private static final int LIT = 0;
    private static final int ONE = 1;
    private static final int CLASS = 2;
    private static final int STAR = 3;
    private static final int DSTAR = 4;
    /** The start of **slash, compiled as DIRS, DSTAR, LIT '/': it skips to after the slash, or goes on to the DSTAR. */
    private static final int DIRS = 5;

    /** A compiled glob pattern: the kind of each token, its byte (LIT) and its class (CLASS). */
    record Glob(int[] kind, int[] lit, boolean[][] cls, String problem) {}

    /** Compiles the glob pattern p[0..n]; a Glob with a problem if it is not valid. */
    static Glob compileGlob(byte[] p, int n) {
        int[] kind = new int[n];
        int[] lit = new int[n];
        boolean[][] cls = new boolean[n][];
        if (n > GLOB_MAX) return new Glob(kind, lit, cls, "it is longer than " + GLOB_MAX + " bytes");
        int m = 0;
        int i = 0;
        while (i < n) {
            int c = p[i] & 0xff;
            if (c == '*') {
                int j = i;
                while (j < n && p[j] == '*') j++;
                if (j - i == 1) {
                    kind[m++] = STAR;
                } else if (j < n && p[j] == '/') {
                    // Any number of whole directories, none too: (**slash) or nothing. One state for it would
                    // leave it in the middle of a name, so that a/**slash/b matched a/xb.
                    kind[m++] = DIRS;
                    kind[m++] = DSTAR;
                    kind[m] = LIT;
                    lit[m++] = '/';
                    j++;
                } else {
                    kind[m++] = DSTAR;
                }
                i = j;
            } else if (c == '?') {
                kind[m++] = ONE;
                i++;
            } else if (c == '[') {
                boolean[] set = new boolean[256];
                i++;
                boolean negate = i < n && (p[i] == '!' || p[i] == '^');
                if (negate) i++;
                boolean first = true;
                while (i < n && (p[i] != ']' || first)) {
                    first = false;
                    int lo = p[i] & 0xff;
                    if (lo == '\\') {
                        if (++i >= n) return new Glob(kind, lit, cls, "a \\ ends it");
                        lo = p[i] & 0xff;
                    }
                    i++;
                    int hi = lo;
                    if (i + 1 < n && p[i] == '-' && p[i + 1] != ']') {
                        i++;
                        hi = p[i] & 0xff;
                        if (hi == '\\') {
                            if (++i >= n) return new Glob(kind, lit, cls, "a \\ ends it");
                            hi = p[i] & 0xff;
                        }
                        i++;
                        if (hi < lo) return new Glob(kind, lit, cls, "a range goes down");
                    }
                    for (int x = lo; x <= hi; x++) set[x] = true;
                }
                if (i >= n) return new Glob(kind, lit, cls, "a [ has no ]");
                i++;
                if (negate) for (int x = 0; x < 256; x++) set[x] = !set[x];
                kind[m] = CLASS;
                cls[m++] = set;
            } else if (c == '\\') {
                if (++i >= n) return new Glob(kind, lit, cls, "a \\ ends it");
                kind[m] = LIT;
                lit[m++] = p[i++] & 0xff;
            } else {
                kind[m] = LIT;
                lit[m++] = c;
                i++;
            }
        }
        return new Glob(Arrays.copyOf(kind, m), lit, cls, null);
    }

    /** Why the glob pattern p[0..n] is not valid, or null if it is. */
    public static String globProblem(byte[] p, int n) {
        return compileGlob(p, n).problem;
    }

    private static void globClose(Glob g, boolean[] on) {
        int m = g.kind.length;
        for (int i = 0; i < m; i++) {
            if (on[i] && g.kind[i] >= STAR) on[i + 1] = true;
            if (on[i] && g.kind[i] == DIRS) on[i + 3] = true;
        }
    }

    /** glob_match of s[0..n] and the compiled pattern g. */
    static boolean globMatch(Glob g, byte[] s, int n) {
        int m = g.kind.length;
        boolean[] on = new boolean[m + 1];
        boolean[] next = new boolean[m + 1];
        on[0] = true;
        globClose(g, on);
        for (int k = 0; k < n; k++) {
            int c = s[k] & 0xff;
            Arrays.fill(next, false);
            boolean any = false;
            for (int i = 0; i < m; i++) {
                if (!on[i]) continue;
                switch (g.kind[i]) {
                    case LIT -> next[i + 1] |= c == g.lit[i];
                    case ONE -> next[i + 1] |= c != '/';
                    case CLASS -> next[i + 1] |= c != '/' && g.cls[i][c];
                    case STAR -> next[i] |= c != '/';
                    case DSTAR -> next[i] = true;
                    default -> { } // DIRS takes no byte itself
                }
            }
            globClose(g, next);
            boolean[] t = on;
            on = next;
            next = t;
            for (boolean x : on) any |= x;
            if (!any) return false;
        }
        return on[m];
    }

    // ------------------------------------------------------------------------------------------------- edit distance

    /** The Levenshtein distance of a[0..an] and b[0..bn], with one row of bn + 1 cells. */
    static long editDistance(byte[] a, int an, byte[] b, int bn) {
        int[] row = new int[bn + 1];
        for (int j = 0; j <= bn; j++) row[j] = j;
        for (int i = 1; i <= an; i++) {
            int diag = row[0];
            row[0] = i;
            for (int j = 1; j <= bn; j++) {
                int up = row[j];
                int best = a[i - 1] == b[j - 1] ? diag : diag + 1;
                if (up + 1 < best) best = up + 1;
                if (row[j - 1] + 1 < best) best = row[j - 1] + 1;
                row[j] = best;
                diag = up;
            }
        }
        return row[bn];
    }

    // ------------------------------------------------------------------------------------------------- durations

    private static final long[] COMPACT_UNIT = {604800, 86400, 3600, 60, 1};

    /**
     * Adds v units of u seconds to the magnitude in acc[0] without passing limit (unsigned): false if it would. acc and
     * limit are unsigned 64-bit numbers held in longs.
     */
    private static boolean addUnits(long[] acc, long v, long u, long limit) {
        if (Long.compareUnsigned(v, Long.divideUnsigned(limit, u)) > 0) return false;
        long add = v * u;
        if (Long.compareUnsigned(add, limit - acc[0]) > 0) return false;
        acc[0] += add;
        return true;
    }

    /** The number at b[i..], digits only, into out[0], with its end; or -1 if there is none, or it passes limit. */
    private static int number(byte[] b, int n, int i, long limit, long[] out) {
        int start = i;
        long v = 0;
        while (i < n && digit(b[i])) {
            int d = b[i] - '0';
            if (Long.compareUnsigned(v, Long.divideUnsigned(limit - d, 10)) > 0) return -1;
            v = v * 10 + d;
            i++;
        }
        out[0] = v;
        return i == start ? -1 : i;
    }

    /** parse_duration of b[0..n] into out[0]: false for Option.None. */
    static boolean parseDuration(byte[] b, int n, long[] out) {
        int i = 0;
        boolean neg = n > 0 && b[0] == '-';
        if (neg) i = 1;
        if (i == n) return false;
        long limit = neg ? Long.MIN_VALUE : Long.MAX_VALUE;
        long[] acc = {0};
        long[] v = {0};
        int rank = -1;
        if (b[i] == 'P') {
            i++;
            boolean time = false;
            boolean any = false;
            boolean timeAny = false;
            while (i < n) {
                if (b[i] == 'T') {
                    if (time) return false;
                    time = true;
                    i++;
                    continue;
                }
                i = number(b, n, i, limit, v);
                if (i < 0 || i >= n) return false;
                int u = switch (b[i]) {
                    case 'W' -> time ? -1 : 0;
                    case 'D' -> time ? -1 : 1;
                    case 'H' -> time ? 2 : -1;
                    case 'M' -> time ? 3 : -1;
                    case 'S' -> time ? 4 : -1;
                    default -> -1;
                };
                if (u <= rank || !addUnits(acc, v[0], COMPACT_UNIT[u], limit)) return false;
                rank = u;
                any = true;
                timeAny |= time;
                i++;
            }
            if (!any || time && !timeAny) return false;
        } else {
            while (true) {
                i = number(b, n, i, limit, v);
                if (i < 0 || i >= n) return false;
                int u = switch (b[i]) {
                    case 'w' -> 0;
                    case 'd' -> 1;
                    case 'h' -> 2;
                    case 'm' -> 3;
                    case 's' -> 4;
                    default -> -1;
                };
                if (u <= rank || !addUnits(acc, v[0], COMPACT_UNIT[u], limit)) return false;
                rank = u;
                i++;
                if (i == n) break;
                if (b[i] == ' ') i++;
            }
        }
        out[0] = neg ? -acc[0] : acc[0];
        return true;
    }

    /** format_duration of s. */
    static byte[] formatDuration(long s) {
        StringBuilder out = new StringBuilder();
        long mag = s;
        if (s < 0) {
            out.append('-');
            mag = -s;
        }
        if (mag == 0) return "0s".getBytes(StandardCharsets.US_ASCII);
        char[] names = {'d', 'h', 'm', 's'};
        long[] units = {86400, 3600, 60, 1};
        for (int k = 0; k < 4; k++) {
            long q = Long.divideUnsigned(mag, units[k]);
            mag = Long.remainderUnsigned(mag, units[k]);
            if (q != 0) out.append(Long.toUnsignedString(q)).append(names[k]);
        }
        return out.toString().getBytes(StandardCharsets.US_ASCII);
    }

    /** format_time of 0 <= s < 86400. */
    static byte[] formatTime(long s) {
        byte[] out = "00:00:00".getBytes(StandardCharsets.US_ASCII);
        long[] parts = {s / 3600, s / 60 % 60, s % 60};
        for (int k = 0; k < 3; k++) {
            out[3 * k] = (byte) ('0' + parts[k] / 10);
            out[3 * k + 1] = (byte) ('0' + parts[k] % 10);
        }
        return out;
    }
}
