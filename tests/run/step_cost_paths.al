// The builtins whose work was moved or recounted for the step budget give what they gave before: last_index_of
// looks from the end for a pattern that almost matches, repeat copies by doubling, to_json writes escapes between
// runs of plain bytes, and from_json reads a float far from 1 as the nearest one, as the C backend does.

struct Pt {
    x: f64,
    y: f32,
}

fn main() {
    // last_index_of: near matches everywhere, overlaps, a match at 0, none, an empty pattern, a single byte.
    print(last_index_of("aaaaaaaaab", "aab"), " ", last_index_of("aaaaaaaaaa", "aab"), " ", last_index_of("aaaa", "aa"));
    print(last_index_of("abcab", "abc"), " ", last_index_of("xyz", "xyzw"), " ", last_index_of("xyz", ""), " ", last_index_of("baaa", 'b'));
    print(last_index_of("ab\nab\n", "\n"), " ", last_index_of("éaé", "é"), " ", index_of("aaaaaaaaab", "aab"));

    // repeat: counts that are and are not powers of two, a pattern of one byte and of several, nothing.
    print(repeat("abc", 1), "|", repeat("abc", 5), "|", repeat("xy", 8), "|", repeat('-', 7), "|", repeat("abc", 0), "|", repeat("", 9), "|");
    let long: str[3000] = repeat("0123456789", 300);
    print(len(long), " ", long[2990..3000], " ", count(long, "90"));

    // to_json: escapes at the start, between and at the end of plain runs; control bytes; UTF-8 kept as it is.
    print(to_json(["\"", "a\"b\\c", "\n\r\tend", "\u{1}x\u{1f}", "zé€", "", "plain"]));

    // from_json: floats far from 1, subnormal, the largest, halfway between two f32 values, and an f32 field.
    let fs: Option<list[f64; 8]> = from_json("[3.141592653589793e-300, 5e-324, 2.4703282292062328e-324, 1.7976931348623157e308, 0.1, -2.5e-310, 1e-400]");
    print(to_json(fs));
    let zeros: Option<list[f64; 1]> = from_json("[0.0000000000000000000000000000000000000000000000000000000000000000000000000000000000000000003141592653589793]");
    print(zeros == Option.Some([3.141592653589793e-91]));
    let p: Option<Pt> = from_json("{\"x\": 2.2250738585072011e-308, \"y\": 1.00000005960464477539062500000000001}");
    print(to_json(p));
    let q: Option<Pt> = from_json("{\"x\": 1e309, \"y\": 1.0}");
    print(to_json(q));
    print(to_json([1.0, 0.1, 5e-324, 1.7976931348623157e308, 3.141592653589793e-300]));
}
