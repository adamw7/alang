// The values docs/STDLIB.md promises for the standard library, checked on both backends: each group is a
// function main calls, so a broken promise traps (R0005) at its assert.
enum Color {
    Red,
    Green,
    Blue,
}

struct P {
    name: str[8],
    age: i64,
}

fn is_even(x: i64) -> bool {
    return x % 2 == 0;
}

fn add(acc: i64, x: i64) -> i64 {
    return acc + x;
}

fn double(x: i64) -> i64 {
    return x * 2;
}

fn by_age(p: P) -> i64 {
    return p.age;
}

fn shorter(a: str[8], b: str[8]) -> bool {
    return len(a) < len(b);
}

fn t_math() {
    assert -1 % 5 == -1;
    assert rem_euclid(-1, 5) == 4;
    assert div_euclid(-7, 2) == -4;
    assert -7 / 2 == -3;
    assert wrapping_add(u8(250), u8(10)) == u8(4);
    assert wrapping_sub(u8(0), u8(1)) == u8(255);
    assert saturating_add(u8(250), u8(10)) == u8(255);
    assert saturating_sub(u8(3), u8(5)) == u8(0);
    assert is_none(checked_sub(u8(3), u8(5)));
    assert checked_add(1, 2) == Option.Some(3);
    assert abs_diff(u8(3), u8(10)) == u8(7);
    assert div_ceil(7, 2) == 4;
    assert is_none(checked_div(7, 0));
    assert is_none(checked_pow(u8(2), 8));
    assert mod_inverse(3, 7) == Option.Some(5);
    assert isqrt(99) == 9;
    assert isqrt(100) == 10;
    assert round(2.345678, 2) == 2.35;
    assert round(0.125, 2) == 0.13;
    assert round(2.5, 0) == round(2.5);
    assert pow_mod(2, 62, 1000000007) == 145586002;
    assert mul_mod(i64.MAX, i64.MAX, 1000000007) == 737564071;
    assert gcd(0, 0) == 0;
    assert lcm(4, 6) == 12;
    assert pow(0, 0) == 1;
    assert abs(pow(2.0, 0.5) - 1.414213562) < 0.000001;
    assert count_ones(255) == 8;
    assert trailing_zeros(8) == 3;
    assert sign(-5) == -1;
    assert clamp(15, 0, 10) == 10;
    assert sum([1, 2, 3]) == 6;
    assert product([2, 3, 4]) == 24;
    assert min([4, 2, 9]) == 2;
    assert max_index([4, 2, 9]) == 2;
    assert abs(median([1.0, 3.0, 2.0, 4.0]) - 2.5) < 0.000001;
    assert abs(variance([2.0, 4.0, 4.0, 4.0, 5.0, 5.0, 7.0, 9.0]) - 4.0) < 0.000001;
    assert abs(stddev([2.0, 4.0, 4.0, 4.0, 5.0, 5.0, 7.0, 9.0]) - 2.0) < 0.000001;
    assert abs(f64.PI - 3.141592653589793) < 0.0000000001;
    assert i64.MAX == 9223372036854775807;
    assert u8.MIN == u8(0);
}

fn t_text() {
    assert index_of("abcabc", "c") == 2;
    assert index_of("abcabc", "c", 3) == 5;
    assert last_index_of("abcabc", "a") == 3;
    assert index_of("abc", "z") == -1;
    assert count("a,b,c", ',') == 2;
    assert strip_prefix("v1.2", 'v') == "1.2";
    assert html_unescape("Q&amp;A &#39;x&#39;") == "Q&A 'x'";
    assert strip_prefix("1.2", 'v') == "1.2";
    assert strip_suffix("file.al", ".al") == "file";
    assert split_once("k=v=w", '=') == Option.Some(("k", "v=w"));
    assert is_none(split_once("kv", '='));
    assert rsplit_once("a.tar.gz", '.') == Option.Some(("a.tar", "gz"));
    assert trim("//a/b//", '/') == "a/b";
    assert trim_start("007", '0') == "7";
    assert trim_end("2.500", '0') == "2.5";
    assert trim("  hi  ") == "hi";
    assert trim_start("  hi ") == "hi ";
    let s: str[16] = "hello world";
    assert s[0..5] == "hello";
    assert s[6..] == "world";
    assert slice(s, 1, 3) == "el";
    let parts: list[str[8]; 4] = split("a,b,c", ",");
    assert len(parts) == 3;
    let joined: str[16] = join(parts, "-");
    assert joined == "a-b-c";
    var small: list[str[8]; 2] = [];
    let fit: bool = try_split(mut small, "a,b,c", ',');
    assert not fit;
    assert len(small) == 0;
    let ws: list[str[8]; 4] = words("  a  b c ");
    assert ws == ["a", "b", "c"];
    let csv: list[str[16]; 4] = split_csv("x,\"a,b\",y");
    assert csv == ["x", "a,b", "y"];
    let r: str[16] = replace("aXbXc", "X", "--");
    assert r == "a--b--c";
    let rp: str[16] = repeat("ab", 3);
    assert rp == "ababab";
    assert capitalize("hello") == "Hello";
    assert eq_ignore_case("HeLLo", "hello");
    assert to_upper("abc") == "ABC";
    var out: str[64] = "";
    append(mut out, "x = ", 3, " ", true, " ", 1.5);
    assert out == "x = 3 true 1.5";
    assert str[24](42) == "42";
    let t1: str[128] = fixed(3.14159, 2);
    assert t1 == "3.14";
    let t2: str[128] = pad_left(7, 3, '0');
    assert t2 == "007";
    let t3: str[128] = pad_right("ab", 4, '.');
    assert t3 == "ab..";
    let t4: str[128] = pad_center("ab", 6, '*');
    assert t4 == "**ab**";
    let t5: str[128] = group_digits(1234567, ',');
    assert t5 == "1,234,567";
    let t6: str[128] = to_base(255, 16);
    assert t6 == "ff";
    assert is_none(parse_i64(" 42 "));
    assert parse_i64(trim(" 42 ")) == Option.Some(42);
    assert parse_i64("ff", 16) == Option.Some(255);
    assert is_none(parse_i64("0xff", 16));
    assert parse_f64(".25") == Option.Some(0.25);
    assert parse_f64("2.5E-3") == Option.Some(0.0025);
    assert parse_f64("3.") == Option.Some(3.0);
    assert is_int("-12");
    assert not is_int("1.5");
    assert re_match("abc123", r"[a-z]+\d+");
    assert re_find("ab12cd", r"\d+") == Option.Some((2, 4));
    let rr: str[16] = re_replace("a1b22c", r"\d+", "#");
    assert rr == "a#b#c";
    let rs: list[str[8]; 4] = re_split("a1b22c", r"\d+");
    assert rs == ["a", "b", "c"];
    assert char_count("héllo") == 5;
    assert len("héllo") == 6;
    assert slice_chars("héllo", 1, 3) == "él";
    assert is_utf8("héllo");
    var cps: list[u32; 8] = [];
    for c in chars("hé") {
        push(mut cps, c);
    }
    assert cps == [u32(104), u32(233)];
    var built: str[8] = "";
    push_char(mut built, u32(233));
    assert built == "é";
    assert is_digit('7');
    assert is_alpha('a');
    assert is_punct('!');
    assert to_upper('a') == 'A';
}

fn t_encoding_and_hashing() {
    let t7: str[128] = base64_encode("hello");
    assert t7 == "aGVsbG8=";
    assert base64_decode("aGVsbG8=") == Option.Some("hello");
    let t8: str[128] = hex_encode("hi");
    assert t8 == "6869";
    assert hex_decode("6869") == Option.Some("hi");
    let t9: str[128] = url_encode("a b&c");
    assert t9 == "a%20b%26c";
    assert url_decode("a%20b") == Option.Some("a b");
    assert sha256("abc") == "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
    assert crc32("123456789") == u32(3421780262);
    assert hash("") == u64(14695981039346656037);
    assert hmac_sha256("key", "The quick brown fox jumps over the lazy dog") == "f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8";
}

fn t_json_and_enums() {
    let js: str[64] = to_json(P(name: "ann", age: 3));
    assert js == "{\"name\": \"ann\", \"age\": 3}";
    let back: Option<P> = from_json("{\"name\": \"bob\", \"age\": 7}");
    assert back == Option.Some(P(name: "bob", age: 7));
    let bad: Option<P> = from_json("{\"name\": 1}");
    assert is_none(bad);
    let t10: str[128] = variant_name(Color.Green);
    assert t10 == "Green";
    let c: Option<Color> = parse_variant("Blue");
    assert c == Option.Some(Color.Blue);
    let none: Option<Color> = parse_variant("Pink");
    assert is_none(none);
    assert len(variants(Color)) == 3;
}

fn t_dates() {
    let d: i64 = unwrap_or(parse_date("2026-11-26"), 0);
    assert format_date(d) == "2026-11-26";
    assert weekday(d) == 4;
    assert parse_date("1970-01-01") == Option.Some(0);
    assert days_from_date(1970, 1, 2) == 1;
    assert date_from_days(0) == (1970, 1, 1);
    let jan31: i64 = days_from_date(2024, 1, 31);
    assert format_date(add_months(jan31, 1)) == "2024-02-29";
    assert is_leap_year(2000);
    assert not is_leap_year(1900);
    assert days_in_month(2023, 2) == 28;
    let t: i64 = unwrap_or(parse_datetime("2026-11-27T10:30:00+01:00"), 0);
    assert format_datetime(t) == "2026-11-27T09:30:00Z";
    assert is_none(parse_date("2026-02-30"));
}

fn t_lists() {
    var xs: list[i64; 8] = [1, 2, 3, 4, 5];
    rotate(mut xs, 2);
    assert xs == [3, 4, 5, 1, 2];
    rotate(mut xs, -2);
    assert xs == [1, 2, 3, 4, 5];
    insert(mut xs, 0, 9);
    assert xs == [9, 1, 2, 3, 4, 5];
    let gone: i64 = remove(mut xs, 0);
    assert gone == 9;
    let front: i64 = pop_front(mut xs);
    assert front == 1;
    retain(mut xs, is_even);
    assert xs == [2, 4];
    extend(mut xs, [6, 6, 7]);
    var d: list[i64; 8] = [1, 1, 2, 1, 1];
    dedup(mut d);
    assert d == [1, 2, 1];
    unique(mut d);
    assert d == [1, 2];
    assert first(xs) == Option.Some(2);
    assert last(xs) == Option.Some(7);
    assert transform([1, 2, 3], double) == [2, 4, 6];
    assert fold([1, 2, 3], 10, add) == 16;
    assert any([1, 3, 4], is_even);
    assert not all([1, 3, 4], is_even);
    assert count_if([1, 2, 4], is_even) == 2;
    assert find_index([1, 3, 4], is_even) == 2;
    assert find_index([1, 3], is_even) == -1;
    let za: list[i64; 4] = [1, 2, 3];
    let zb: list[str[4]; 4] = ["a", "b"];
    let z: list[(i64, str[4]); 4] = zip(za, zb);
    assert len(z) == 2;
    assert z[1] == (2, "b");
    let sorted: list[i64; 8] = [1, 3, 3, 5, 8];
    assert binary_search(sorted, 5) == 3;
    assert binary_search(sorted, 4) == -1;
    assert lower_bound(sorted, 3) == 1;
    assert upper_bound(sorted, 3) == 3;
    assert is_sorted(sorted);
    assert compare("a", "b") == -1;
    var ps: list[P; 4] = [P(name: "b", age: 2), P(name: "a", age: 1), P(name: "c", age: 1)];
    sort_by_key(mut ps, by_age);
    assert ps[0].name == "a";
    assert ps[1].name == "c";
    var ss: list[str[8]; 4] = ["ccc", "a", "bb"];
    let pair: list[str[8]; 2] = ["ccc", "a"];
    sort_by(mut ss, shorter);
    assert ss == ["a", "bb", "ccc"];
    assert min_by(pair, shorter) == "a";
    var h: list[i64; 8] = [];
    heap_push(mut h, 5);
    heap_push(mut h, 1);
    heap_push(mut h, 3);
    let lo: i64 = heap_pop(mut h);
    assert lo == 1;
    var perm: list[i64; 4] = [3, 1, 2];
    sort(mut perm);
    var n: i64 = 0;
    var more: bool = true;
    while more limit 5040 {
        n += 1;
        more = next_permutation(mut perm);
    }
    assert n == 6;
    var idx: [i64; 2] = [0, 1];
    var combos: i64 = 0;
    var more2: bool = true;
    while more2 limit 100 {
        combos += 1;
        more2 = next_combination(mut idx, 4);
    }
    assert combos == 6;
    let fq: map[str[4], i64; 8] = frequencies(["b", "a", "b"]);
    assert fq["b"] == 2;
    assert keys(fq) == ["a", "b"];
    let ps2: [i64; 3] = prefix_sums([1, 2, 3]);
    assert ps2 == [1, 3, 6];
    var rng: u64 = 42;
    let r1: i64 = random_int(mut rng, 1, 6);
    assert 1 <= r1 and r1 <= 6;
    var wsum: i64 = 0;
    for w in windows([1, 2, 3, 4], 2) {
        wsum += sum(w);
    }
    assert wsum == 15;
    var nch: i64 = 0;
    for ch in chunks([1, 2, 3, 4, 5], 2) {
        nch += 1;
    }
    assert nch == 3;
}

fn t_maps_and_sets() {
    var m: map[str[8], i64; 8] = [];
    m["b"] = 2;
    m["a"] = 1;
    m["c"] = get_or(m, "c", 0) + 1;
    assert keys(m) == ["a", "b", "c"];
    assert values(m) == [1, 2, 1];
    assert get(m, "z") == Option.None;
    assert first_key(m) == Option.Some("a");
    assert last_key(m) == Option.Some("c");
    assert floor_key(m, "bb") == Option.Some("b");
    assert ceil_key(m, "bb") == Option.Some("c");
    remove(mut m, "a");
    assert not contains(m, "a");
    var s: set[i64; 8] = [];
    insert(mut s, 3);
    insert(mut s, 1);
    insert(mut s, 3);
    assert len(s) == 2;
    let t: set[i64; 8] = [1, 5];
    assert union(s, t) == [1, 3, 5];
    assert intersection(s, t) == [1];
    assert difference(s, t) == [3];
    assert symmetric_difference(s, t) == [3, 5];
    assert is_subset([1], s);
}

fn t_secrets() {
    let k: Secret<str[8]> = seal("k");
    assert secret_eq(k, "k");
    assert not secret_eq(k, "j");
}

fn main() {
    t_math();
    print("math ok");
    t_text();
    print("text ok");
    t_encoding_and_hashing();
    print("encoding_and_hashing ok");
    t_json_and_enums();
    print("json_and_enums ok");
    t_dates();
    print("dates ok");
    t_lists();
    print("lists ok");
    t_maps_and_sets();
    print("maps_and_sets ok");
    t_secrets();
    print("secrets ok");
}
