package alang.interp;

import alang.interp.Values.StrV;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * The text of the web in the reference interpreter: the parts of a URL (url_scheme, url_host, url_port, url_path,
 * query_get), one value of a JSON text (json_get), escaping for HTML and CSV (html_escape, csv_field), Base64 for URLs
 * (base64url_encode, base64url_decode), and fitting text into less room (truncate, collapse_space). The C prelude does
 * the same, byte for byte, in its functions of the same names.
 */
final class WebText {
    private WebText() {}

    // ------------------------------------------------------------------------------------------------- URLs

    /**
     * The parts of a URL, as offsets into its bytes: the scheme 0..schemeEnd, the host hostFrom..hostTo, the port
     * portFrom..portTo (empty when none is written), the path pathFrom..pathTo and the query queryFrom..queryTo (-1
     * when there is no ?).
     */
    record Url(int schemeEnd, int hostFrom, int hostTo, int portFrom, int portTo, int pathFrom, int pathTo, int queryFrom,
               int queryTo) {}

    private static boolean alpha(int c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
    }

    private static boolean digit(int c) {
        return c >= '0' && c <= '9';
    }

    private static boolean hexDigit(int c) {
        return digit(c) || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F';
    }

    /** The URL in the first n bytes of b, or null: see url_scheme for what is one. */
    static Url parseUrl(byte[] b, int n) {
        for (int i = 0; i < n; i++) {
            int c = b[i] & 0xff;
            if (c < 0x21 || c > 0x7e || c == '\\') return null;
        }
        if (n == 0 || !alpha(b[0])) return null;
        int i = 1;
        while (i < n && (alpha(b[i]) || digit(b[i]) || b[i] == '+' || b[i] == '-' || b[i] == '.')) i++;
        if (i + 2 >= n || b[i] != ':' || b[i + 1] != '/' || b[i + 2] != '/') return null;
        int schemeEnd = i;
        int from = i + 3;
        int end = from;
        while (end < n && b[end] != '/' && b[end] != '?' && b[end] != '#') end++;
        int at = -1;
        for (int j = from; j < end; j++) {
            if (b[j] == '@') {
                if (at >= 0) return null;
                at = j;
            }
        }
        int hostFrom = at >= 0 ? at + 1 : from;
        int hostTo;
        int k = hostFrom;
        if (k < end && b[k] == '[') {
            k++;
            while (k < end && (hexDigit(b[k]) || b[k] == ':' || b[k] == '.')) k++;
            if (k >= end || b[k] != ']' || k == hostFrom + 1) return null;
            hostTo = ++k;
        } else {
            while (k < end && (alpha(b[k]) || digit(b[k]) || b[k] == '-' || b[k] == '.' || b[k] == '_')) k++;
            if (k == hostFrom) return null;
            hostTo = k;
        }
        int portFrom = hostTo;
        int portTo = hostTo;
        if (k < end) {
            if (b[k] != ':') return null;
            portFrom = ++k;
            long port = 0;
            while (k < end && digit(b[k]) && k - portFrom < 5) port = port * 10 + (b[k++] - '0');
            if (k < end || port > 65535) return null;
            portTo = k;
        }
        int pathTo = end;
        while (pathTo < n && b[pathTo] != '?' && b[pathTo] != '#') pathTo++;
        int queryFrom = -1;
        int queryTo = -1;
        if (pathTo < n && b[pathTo] == '?') {
            queryFrom = pathTo + 1;
            queryTo = queryFrom;
            while (queryTo < n && b[queryTo] != '#') queryTo++;
        }
        return new Url(schemeEnd, hostFrom, hostTo, portFrom, portTo, end, pathTo, queryFrom, queryTo);
    }

    private static StrV part(StrV s, int from, int to, boolean lower) {
        byte[] out = new byte[s.b.length];
        for (int i = from; i < to; i++) {
            int c = s.b[i] & 0xff;
            out[i - from] = (byte) (lower ? Stdlib.toLower(c) : c);
        }
        return new StrV(out, to - from);
    }

    /** url_scheme, url_host or url_path (which, 0 to 2) of s, or null. */
    static StrV urlPart(StrV s, int which, Meter cost) {
        cost.bytes(s.len);
        Url u = parseUrl(s.b, s.len);
        if (u == null) return null;
        return switch (which) {
            case 0 -> part(s, 0, u.schemeEnd, true);
            case 1 -> part(s, u.hostFrom, u.hostTo, true);
            default -> part(s, u.pathFrom, u.pathTo, false);
        };
    }

    /** url_port of s, or null. */
    static Long urlPort(StrV s, Meter cost) {
        cost.bytes(s.len);
        Url u = parseUrl(s.b, s.len);
        if (u == null) return null;
        if (u.portTo > u.portFrom) {
            long port = 0;
            for (int i = u.portFrom; i < u.portTo; i++) port = port * 10 + (s.b[i] - '0');
            return port;
        }
        String scheme = new String(part(s, 0, u.schemeEnd, true).b, 0, u.schemeEnd, StandardCharsets.US_ASCII);
        return switch (scheme) {
            case "http", "ws" -> 80L;
            case "https", "wss" -> 443L;
            default -> null;
        };
    }

    private static int hexValue(int c) {
        return digit(c) ? c - '0' : (c | 0x20) - 'a' + 10;
    }

    /** b[from..to] with + as a space and %XX as its byte, into out from 0; its length, or -1 for a bad %. */
    private static int formDecode(byte[] b, int from, int to, byte[] out) {
        int n = 0;
        for (int i = from; i < to; i++) {
            int c = b[i] & 0xff;
            if (c == '%') {
                if (i + 2 >= to || !hexDigit(b[i + 1]) || !hexDigit(b[i + 2])) return -1;
                out[n++] = (byte) (hexValue(b[i + 1]) * 16 + hexValue(b[i + 2]));
                i += 2;
            } else {
                out[n++] = (byte) (c == '+' ? ' ' : c);
            }
        }
        return n;
    }

    /** query_get(s, key), or null. */
    static StrV queryGet(StrV s, StrV key, Meter cost) {
        cost.bytes(s.len + key.len);
        Url u = parseUrl(s.b, s.len);
        if (u == null || u.queryFrom < 0) return null;
        byte[] buf = new byte[s.b.length];
        int i = u.queryFrom;
        while (i <= u.queryTo) {
            int end = i;
            while (end < u.queryTo && s.b[end] != '&') end++;
            int eq = i;
            while (eq < end && s.b[eq] != '=') eq++;
            if (end > i) {
                int n = formDecode(s.b, i, eq, buf);
                if (n == key.len && Arrays.equals(buf, 0, n, key.b, 0, n)) {
                    int m = eq < end ? formDecode(s.b, eq + 1, end, buf) : 0;
                    return m < 0 ? null : new StrV(Arrays.copyOf(buf, s.b.length), m);
                }
            }
            i = end + 1;
        }
        return null;
    }

    // ------------------------------------------------------------------------------------------------- JSON

    static final int JSON_MAX_DEPTH = 64;

    private static int ws(byte[] b, int n, int i) {
        while (i < n && (b[i] == ' ' || b[i] == '\t' || b[i] == '\n' || b[i] == '\r')) i++;
        return i;
    }

    /** The four hexadecimal digits at b[i..i+4] as a number, or -1. */
    private static int hex4(byte[] b, int n, int i) {
        if (i + 4 > n) return -1;
        int v = 0;
        for (int k = 0; k < 4; k++) {
            if (!hexDigit(b[i + k])) return -1;
            v = v * 16 + hexValue(b[i + k]);
        }
        return v;
    }

    /**
     * The JSON string that starts at b[i], the ", decoded into out from 0 when out is not null: the position after
     * its closing ", and the length decoded in len[0]; or -1 if it is not a well-formed string.
     */
    private static int string(byte[] b, int n, int i, byte[] out, int[] len) {
        i++;
        int o = 0;
        while (i < n) {
            int c = b[i] & 0xff;
            if (c == '"') {
                len[0] = o;
                return i + 1;
            }
            if (c < 0x20) return -1;
            if (c != '\\') {
                if (out != null) out[o] = (byte) c;
                o++;
                i++;
                continue;
            }
            if (i + 1 >= n) return -1;
            int e = b[i + 1];
            int cp;
            i += 2;
            switch (e) {
                case '"', '\\', '/' -> cp = e;
                case 'b' -> cp = 8;
                case 'f' -> cp = 12;
                case 'n' -> cp = 10;
                case 'r' -> cp = 13;
                case 't' -> cp = 9;
                case 'u' -> {
                    cp = hex4(b, n, i);
                    if (cp < 0) return -1;
                    i += 4;
                    if (cp >= 0xdc00 && cp <= 0xdfff) return -1;
                    if (cp >= 0xd800 && cp <= 0xdbff) {
                        if (i + 1 >= n || b[i] != '\\' || b[i + 1] != 'u') return -1;
                        int lo = hex4(b, n, i + 2);
                        if (lo < 0xdc00 || lo > 0xdfff) return -1;
                        i += 6;
                        cp = 0x10000 + ((cp - 0xd800) << 10) + (lo - 0xdc00);
                    }
                }
                default -> {
                    return -1;
                }
            }
            o = putUtf8(out, o, cp);
        }
        return -1;
    }

    private static int putUtf8(byte[] out, int o, int cp) {
        int n = cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
        if (out != null) {
            if (n == 1) {
                out[o] = (byte) cp;
            } else {
                for (int k = n - 1; k > 0; k--) {
                    out[o + k] = (byte) (0x80 | (cp & 0x3f));
                    cp >>= 6;
                }
                out[o] = (byte) ((n == 2 ? 0xc0 : n == 3 ? 0xe0 : 0xf0) | cp);
            }
        }
        return o + n;
    }

    /** The number that starts at b[i]: the position after it, or -1 if it is not a JSON number. */
    private static int number(byte[] b, int n, int i) {
        if (i < n && b[i] == '-') i++;
        if (i >= n || !digit(b[i])) return -1;
        if (b[i] == '0') {
            i++;
        } else {
            while (i < n && digit(b[i])) i++;
        }
        if (i < n && b[i] == '.') {
            i++;
            if (i >= n || !digit(b[i])) return -1;
            while (i < n && digit(b[i])) i++;
        }
        if (i < n && (b[i] == 'e' || b[i] == 'E')) {
            i++;
            if (i < n && (b[i] == '+' || b[i] == '-')) i++;
            if (i >= n || !digit(b[i])) return -1;
            while (i < n && digit(b[i])) i++;
        }
        return i;
    }

    private static int word(byte[] b, int n, int i, String w) {
        for (int k = 0; k < w.length(); k++) if (i + k >= n || b[i + k] != w.charAt(k)) return -1;
        return i + w.length();
    }

    /**
     * The value that starts at b[i] (after any whitespace): the position after it, or -1 if it is not well-formed
     * JSON nested at most JSON_MAX_DEPTH deep. Goes through it with a loop, one bit of {@code inObject} for each open
     * array (0) or object (1).
     */
    static int skipValue(byte[] b, int n, int i) {
        long inObject = 0;
        int depth = 0;
        int[] len = new int[1];
        boolean wantValue = true;
        while (true) {
            i = ws(b, n, i);
            if (wantValue) {
                if (i >= n) return -1;
                int c = b[i];
                if (c == '[' || c == '{') {
                    if (depth == JSON_MAX_DEPTH) return -1;
                    inObject = inObject << 1 | (c == '{' ? 1 : 0);
                    depth++;
                    i = ws(b, n, i + 1);
                    if (i < n && b[i] == (c == '[' ? ']' : '}')) {
                        i++;
                        depth--;
                        inObject >>>= 1;
                        wantValue = false;
                    } else if (c == '{') {
                        if (i >= n || b[i] != '"' || (i = string(b, n, i, null, len)) < 0) return -1;
                        i = ws(b, n, i);
                        if (i >= n || b[i] != ':') return -1;
                        i++;
                    }
                    continue;
                }
                i = c == '"' ? string(b, n, i, null, len) : c == 't' ? word(b, n, i, "true") : c == 'f' ? word(b, n, i, "false")
                    : c == 'n' ? word(b, n, i, "null") : number(b, n, i);
                if (i < 0) return -1;
                wantValue = false;
                continue;
            }
            if (depth == 0) return i;
            boolean object = (inObject & 1) == 1;
            if (i >= n) return -1;
            if (b[i] == (object ? '}' : ']')) {
                i++;
                depth--;
                inObject >>>= 1;
                continue;
            }
            if (b[i] != ',') return -1;
            i = ws(b, n, i + 1);
            if (object) {
                if (i >= n || b[i] != '"' || (i = string(b, n, i, null, len)) < 0) return -1;
                i = ws(b, n, i);
                if (i >= n || b[i] != ':') return -1;
                i++;
            }
            wantValue = true;
        }
    }

    /**
     * The next reference token of the JSON pointer p from p[i], a '/': unescaped into tok from 0, with its length in
     * len[0]; the position after it, or -1 for a ~ not followed by 0 or 1.
     */
    private static int token(byte[] p, int n, int i, byte[] tok, int[] len) {
        i++;
        int o = 0;
        while (i < n && p[i] != '/') {
            if (p[i] == '~') {
                if (i + 1 >= n || p[i + 1] != '0' && p[i + 1] != '1') return -1;
                tok[o++] = (byte) (p[i + 1] == '0' ? '~' : '/');
                i += 2;
            } else {
                tok[o++] = p[i++];
            }
        }
        len[0] = o;
        return i;
    }

    /** json_get(s, pointer), or null. */
    static StrV jsonGet(StrV s, StrV pointer, Meter cost) {
        int at = jsonAt(s, pointer, cost);
        if (at < 0) return null;
        byte[] b = s.b;
        int n = s.len;
        int[] len = new int[1];
        byte[] out = new byte[b.length];
        if (b[at] == '"') {
            string(b, n, at, out, len);
            return new StrV(out, len[0]);
        }
        int to = skipValue(b, n, at);
        // skipValue also passes the whitespace after the value, which is not part of it: {"a": 1 } has a at "1".
        while (to > at && (b[to - 1] == ' ' || b[to - 1] == '\t' || b[to - 1] == '\n' || b[to - 1] == '\r')) to--;
        System.arraycopy(b, at, out, 0, to - at);
        return new StrV(out, to - at);
    }

    /**
     * Where the value at pointer starts in the JSON text s, as json_get finds it: its position, or -1 where json_get gives
     * Option.None. The text is then one well-formed JSON value.
     */
    static int jsonAt(StrV s, StrV pointer, Meter cost) {
        cost.bytes(3L * s.len + pointer.len);
        cost.bytesOneByOne(s.len);
        byte[] b = s.b;
        int n = s.len;
        if (!Stdlib.isUtf8(s, new Meter(0)) || pointer.len > 0 && pointer.b[0] != '/') return -1;
        int start = ws(b, n, 0);
        int end = skipValue(b, n, start);
        if (end < 0 || ws(b, n, end) != n) return -1;
        byte[] tok = new byte[pointer.len];
        byte[] key = new byte[n];
        int[] len = new int[1];
        int at = start;
        for (int p = 0; p < pointer.len; ) {
            p = token(pointer.b, pointer.len, p, tok, len);
            if (p < 0) return -1;
            int tlen = len[0];
            if (b[at] == '{') {
                int found = -1;
                int i = ws(b, n, at + 1);
                while (b[i] == '"') {
                    i = string(b, n, i, key, len);
                    boolean match = len[0] == tlen && Arrays.equals(key, 0, tlen, tok, 0, tlen);
                    i = ws(b, n, ws(b, n, i) + 1);
                    if (match) {
                        if (found >= 0) return -1;
                        found = i;
                    }
                    i = ws(b, n, skipValue(b, n, i));
                    if (b[i] == ',') i = ws(b, n, i + 1);
                }
                // Each token scans the members of its object again, the matched one's subtree included.
                cost.bytes(3L * (i - at));
                if (found < 0) return -1;
                at = found;
            } else if (b[at] == '[') {
                long index = 0;
                if (tlen == 0 || tlen > 1 && tok[0] == '0') return -1;
                for (int k = 0; k < tlen; k++) {
                    if (!digit(tok[k]) || index > Integer.MAX_VALUE) return -1;
                    index = index * 10 + (tok[k] - '0');
                }
                int i = ws(b, n, at + 1);
                if (b[i] == ']') return -1;
                for (long k = 0; k < index; k++) {
                    int from = i;
                    i = ws(b, n, skipValue(b, n, i));
                    // Each token scans the elements before the one it names again.
                    cost.bytes(3L * (i - from));
                    if (b[i] == ']') return -1;
                    i = ws(b, n, i + 1);
                }
                at = i;
            } else {
                return -1;
            }
        }
        return at;
    }

    /** json_len(s, pointer), or -1. */
    static long jsonLen(StrV s, StrV pointer, Meter cost) {
        int at = jsonAt(s, pointer, cost);
        if (at < 0) return -1;
        byte[] b = s.b;
        int n = s.len;
        if (b[at] != '[' && b[at] != '{') return -1;
        boolean object = b[at] == '{';
        int[] len = new int[1];
        int i = ws(b, n, at + 1);
        long count = 0;
        while (b[i] != (object ? '}' : ']')) {
            if (object) i = ws(b, n, ws(b, n, string(b, n, i, null, len)) + 1);
            i = ws(b, n, skipValue(b, n, i));
            count++;
            if (b[i] == ',') i = ws(b, n, i + 1);
        }
        cost.bytes(i - at);
        return count;
    }

    /**
     * json_keys(s, pointer) with keys of at most keyCap bytes and at most listCap of them, or null: the keys, each
     * unescaped.
     */
    static java.util.List<byte[]> jsonKeys(StrV s, StrV pointer, int keyCap, int listCap, Meter cost) {
        int at = jsonAt(s, pointer, cost);
        if (at < 0) return null;
        byte[] b = s.b;
        int n = s.len;
        if (b[at] != '{') return null;
        int[] len = new int[1];
        byte[] key = new byte[n];
        java.util.List<byte[]> keys = new java.util.ArrayList<>();
        int i = ws(b, n, at + 1);
        while (b[i] != '}') {
            i = string(b, n, i, key, len);
            if (len[0] > keyCap || keys.size() == listCap) return null;
            byte[] k = Arrays.copyOf(key, len[0]);
            for (byte[] other : keys) {
                cost.elements(1);
                if (Arrays.equals(other, k)) return null;
            }
            keys.add(k);
            i = ws(b, n, ws(b, n, i) + 1);
            i = ws(b, n, skipValue(b, n, i));
            if (b[i] == ',') i = ws(b, n, i + 1);
        }
        cost.bytes(i - at);
        return keys;
    }

    // ------------------------------------------------------------------------------------------------- building URLs

    /** query_set(url, key, value), or null if url is not a URL. */
    static byte[] querySet(StrV url, StrV key, StrV value, Meter cost) {
        cost.bytes(url.len + 3L * (key.len + value.len));
        byte[] b = url.b;
        int n = url.len;
        Url u = parseUrl(b, n);
        if (u == null) return null;
        ByteArrayOutputStream pair = new ByteArrayOutputStream();
        pair.writeBytes(Codecs.urlEncode(key));
        pair.write('=');
        pair.writeBytes(Codecs.urlEncode(value));
        byte[] kv = pair.toByteArray();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (u.queryFrom < 0) {
            out.write(b, 0, u.pathTo);
            out.write('?');
            out.writeBytes(kv);
            out.write(b, u.pathTo, n - u.pathTo);
            return out.toByteArray();
        }
        out.write(b, 0, u.queryFrom);
        if (u.queryTo == u.queryFrom) {
            out.writeBytes(kv);
        } else {
            byte[] dec = new byte[n];
            boolean placed = false;
            boolean first = true;
            for (int i = u.queryFrom; i <= u.queryTo; ) {
                int end = i;
                while (end < u.queryTo && b[end] != '&') end++;
                int eq = i;
                while (eq < end && b[eq] != '=') eq++;
                boolean match = false;
                if (end > i) {
                    int m = formDecode(b, i, eq, dec);
                    match = m == key.len && Arrays.equals(dec, 0, m, key.b, 0, m);
                }
                if (!match || !placed) {
                    if (!first) out.write('&');
                    first = false;
                    if (match) {
                        out.writeBytes(kv);
                        placed = true;
                    } else {
                        out.write(b, i, end - i);
                    }
                }
                i = end + 1;
            }
            if (!placed) {
                out.write('&');
                out.writeBytes(kv);
            }
        }
        out.write(b, u.queryTo, n - u.queryTo);
        return out.toByteArray();
    }

    /**
     * Appends the path in[from..to] to out with its . and .. segments taken out (RFC 3986 section 5.2.4, remove_dot_segments).
     */
    private static void removeDots(byte[] in, int from, int to, ByteArrayOutputStream out) {
        byte[] o = new byte[to - from + 1];
        int w = 0;
        int i = from;
        while (i < to) {
            int left = to - i;
            if (left >= 3 && in[i] == '.' && in[i + 1] == '.' && in[i + 2] == '/') {
                i += 3;
            } else if (left >= 2 && in[i] == '.' && in[i + 1] == '/') {
                i += 2;
            } else if (left >= 3 && in[i] == '/' && in[i + 1] == '.' && in[i + 2] == '/') {
                i += 2;
            } else if (left == 2 && in[i] == '/' && in[i + 1] == '.') {
                o[w++] = '/';
                i = to;
            } else if (left >= 4 && in[i] == '/' && in[i + 1] == '.' && in[i + 2] == '.' && in[i + 3] == '/') {
                while (w > 0 && o[w - 1] != '/') w--;
                if (w > 0) w--;
                i += 3;
            } else if (left == 3 && in[i] == '/' && in[i + 1] == '.' && in[i + 2] == '.') {
                while (w > 0 && o[w - 1] != '/') w--;
                if (w > 0) w--;
                o[w++] = '/';
                i = to;
            } else if (left == 1 && in[i] == '.' || left == 2 && in[i] == '.' && in[i + 1] == '.') {
                i = to;
            } else {
                o[w++] = in[i++];
                while (i < to && in[i] != '/') o[w++] = in[i++];
            }
        }
        out.write(o, 0, w);
    }

    /** url_join(base, ref), or null. */
    static byte[] urlJoin(StrV base, StrV ref, Meter cost) {
        cost.bytes(3L * (base.len + ref.len));
        byte[] b = base.b;
        byte[] r = ref.b;
        int rn = ref.len;
        Url bu = parseUrl(b, base.len);
        if (bu == null) return null;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int k = 0;
        if (rn > 0 && alpha(r[0])) {
            k = 1;
            while (k < rn && (alpha(r[k]) || digit(r[k]) || r[k] == '+' || r[k] == '-' || r[k] == '.')) k++;
        }
        if (k > 0 && k < rn && r[k] == ':') {
            // A reference with a scheme of its own: a URL, its path's dot segments taken out.
            Url ru = parseUrl(r, rn);
            if (ru == null) return null;
            out.write(r, 0, ru.pathFrom);
            removeDots(r, ru.pathFrom, ru.pathTo, out);
            out.write(r, ru.pathTo, rn - ru.pathTo);
        } else if (rn >= 2 && r[0] == '/' && r[1] == '/') {
            out.write(b, 0, bu.schemeEnd + 1);
            int end = 2;
            while (end < rn && r[end] != '/' && r[end] != '?' && r[end] != '#') end++;
            int pathTo = end;
            while (pathTo < rn && r[pathTo] != '?' && r[pathTo] != '#') pathTo++;
            out.write(r, 0, end);
            removeDots(r, end, pathTo, out);
            out.write(r, pathTo, rn - pathTo);
        } else {
            int pathTo = 0;
            while (pathTo < rn && r[pathTo] != '?' && r[pathTo] != '#') pathTo++;
            out.write(b, 0, bu.pathFrom);
            if (pathTo == 0) {
                // The base's path, and its query unless the reference has one.
                out.write(b, bu.pathFrom, bu.pathTo - bu.pathFrom);
                if (rn > 0 && r[0] == '?') {
                    out.write(r, 0, rn);
                } else {
                    int baseQueryTo = bu.queryFrom < 0 ? bu.pathTo : bu.queryTo;
                    out.write(b, bu.pathTo, baseQueryTo - bu.pathTo);
                    out.write(r, 0, rn);
                }
            } else {
                byte[] merged;
                int mn;
                if (r[0] == '/') {
                    merged = r;
                    mn = pathTo;
                } else {
                    int slash = bu.pathTo - 1;
                    while (slash >= bu.pathFrom && b[slash] != '/') slash--;
                    int keep = bu.pathTo == bu.pathFrom ? 0 : slash + 1 - bu.pathFrom;
                    merged = new byte[keep + 1 + pathTo];
                    mn = 0;
                    if (bu.pathTo == bu.pathFrom) merged[mn++] = '/';
                    System.arraycopy(b, bu.pathFrom, merged, mn, keep);
                    mn += keep;
                    System.arraycopy(r, 0, merged, mn, pathTo);
                    mn += pathTo;
                }
                removeDots(merged, 0, mn, out);
                out.write(r, pathTo, rn - pathTo);
            }
        }
        byte[] t = out.toByteArray();
        return parseUrl(t, t.length) == null ? null : t;
    }

    // ------------------------------------------------------------------------------------------------- escaping

    private static void ascii(ByteArrayOutputStream out, String text) {
        out.writeBytes(text.getBytes(StandardCharsets.US_ASCII));
    }

    /** html_escape(s). */
    static byte[] htmlEscape(StrV s) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(s.len);
        for (int i = 0; i < s.len; i++) {
            int c = s.b[i] & 0xff;
            switch (c) {
                case '&' -> ascii(out, "&amp;");
                case '<' -> ascii(out, "&lt;");
                case '>' -> ascii(out, "&gt;");
                case '"' -> ascii(out, "&quot;");
                case '\'' -> ascii(out, "&#39;");
                default -> out.write(c);
            }
        }
        return out.toByteArray();
    }

    /** csv_field(s, sep). */
    static byte[] csvField(StrV s, int sep) {
        boolean guard = s.len > 0 && (s.b[0] == '=' || s.b[0] == '+' || s.b[0] == '-' || s.b[0] == '@' || s.b[0] == '\t'
            || s.b[0] == '\r') && !Stdlib.isFloat(s, new Meter(0));
        boolean quote = false;
        for (int i = 0; i < s.len; i++) {
            int c = s.b[i] & 0xff;
            if (c == sep || c == '"' || c == '\r' || c == '\n') quote = true;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(s.len + 3);
        if (quote) out.write('"');
        if (guard) out.write('\'');
        for (int i = 0; i < s.len; i++) {
            if (s.b[i] == '"') out.write('"');
            out.write(s.b[i]);
        }
        if (quote) out.write('"');
        return out.toByteArray();
    }

    // ------------------------------------------------------------------------------------------------- Base64 for URLs

    /** base64url_encode: Base64 with - and _, without padding. */
    static byte[] base64UrlEncode(byte[] in) {
        byte[] std = Codecs.base64Encode(in);
        int n = std.length;
        while (n > 0 && std[n - 1] == '=') n--;
        byte[] out = Arrays.copyOf(std, n);
        for (int i = 0; i < n; i++) out[i] = (byte) (out[i] == '+' ? '-' : out[i] == '/' ? '_' : out[i]);
        return out;
    }

    /** base64url_decode, or null: with - and _, with or without its padding. */
    static byte[] base64UrlDecode(StrV s) {
        if (s.len % 4 == 1) return null;
        int pad = (4 - s.len % 4) % 4;
        byte[] std = new byte[s.len + pad];
        for (int i = 0; i < s.len; i++) {
            int c = s.b[i];
            if (c == '+' || c == '/' || c == '=' && pad > 0) return null;
            std[i] = (byte) (c == '-' ? '+' : c == '_' ? '/' : c);
        }
        for (int i = 0; i < pad; i++) std[s.len + i] = '=';
        return Codecs.base64Decode(new StrV(std, std.length));
    }

    // ------------------------------------------------------------------------------------------------- fitting

    /** The length of truncate(s, max, suffix), whose bytes are s's up to it and then the suffix, if cut. */
    static int truncateKeep(StrV s, long max, int suffixLen) {
        if (s.len <= max) return s.len;
        int keep = (int) (max - suffixLen);
        while (keep > 0 && (s.b[keep] & 0xc0) == 0x80) keep--;
        return keep;
    }

    /** collapse_space(s), into a str of the capacity of s. */
    static StrV collapseSpace(StrV s) {
        byte[] out = new byte[s.b.length];
        int n = 0;
        boolean space = false;
        for (int i = 0; i < s.len; i++) {
            int c = s.b[i] & 0xff;
            if (Stdlib.isSpace(c)) {
                space = n > 0;
            } else {
                if (space) out[n++] = ' ';
                space = false;
                out[n++] = (byte) c;
            }
        }
        return new StrV(out, n);
    }
}
