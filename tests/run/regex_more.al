// Named groups (?<name>...) and re_group, lookarounds (?= (?! (?<= (?<!, and backreferences \1 and \k<name>.
fn date_parts(s: str[32]) -> str[64] {
    let p: str[64] = r"(?<y>\d{4})-(?<m>\d\d)-(?<d>\d\d)";
    let m: Option<list[str[16]; 4]> = re_captures(s, p);
    var out: str[64] = "";
    if let Option.Some(g) = m {
        append(mut out, "day ", g[re_group(p, "d")], " of month ", g[re_group(p, "m")], " in ", g[re_group(p, "y")]);
    } else {
        append(mut out, "no date");
    }
    return out;
}

// 1234567 -> 1,234,567: a comma at each place with digits before it and a multiple of three after it.
fn thousands(digits: str[32]) -> str[48] {
    let out: str[48] = re_replace(digits, r"(?<=\d)(?=(?:\d{3})+$)", ",");
    return out;
}

fn main() {
    named();
    lookarounds();
    backreferences();
}

fn named() {
    print(date_parts("due 2026-12-14."));
    print(date_parts("someday"));
    print(re_group(r"(a)(?<second>b)(?:c)(?<fourth>d)", "fourth"));
}

fn lookarounds() {
    print(thousands("1234567"), " ", thousands("12"), " ", thousands("100000"));
    // A word not followed by a colon, a price without its sign, and a b not after an a.
    print(re_find("key: value", r"\w+(?!\w|:)"));
    let price: Option<list[str[8]; 1]> = re_captures("total $42 due", r"(?<=\$)\d+");
    print(price);
    print(re_find("ab cb", r"(?<!a)b"));
    // A password check: at least one digit and one capital letter, eight or more characters.
    print(re_match("Secret12", r"(?=.*\d)(?=.*[A-Z]).{8,}"), " ", re_match("secret12", r"(?=.*\d)(?=.*[A-Z]).{8,}"));
    // A lookbehind of any length.
    print(re_find("<b>bold</b>", r"(?<=<b>.*)[a-z]+(?=</)"));
    let parts: list[str[8]; 8] = re_split("a1b2c3", r"(?<=\d)");
    print(parts);
}

fn backreferences() {
    print(re_match("abcabc", r"(\w+)\1"), " ", re_match("abcabd", r"(\w+)\1"));
    let doubled: Option<list[str[16]; 2]> = re_captures("this is is a test", r"(\w+) \1");
    print(doubled);
    let tag: Option<list[str[16]; 3]> = re_captures("<em>hi</em> <b>x</i>", r"<(?<t>\w+)>(\w*)</\k<t>>");
    print(tag);
    let once: str[32] = re_replace("aa bb cd ee", r"(\w)\1", "_");
    print(once);
    print(re_find("xyz", r"(q)?\1"));
}

test "named groups" {
    assert re_group(r"(?<a>x)(?<b>y)", "b") == 2;
    assert date_parts("1999-01-02") == "day 02 of month 01 in 1999";
}

test "lookarounds" {
    assert thousands("1000") == "1,000";
    assert re_find("foobar foobaz", r"foo(?!bar)") == Option.Some((7, 10));
    assert not re_match("ab", r"a(?=c)b");
}

test "backreferences" {
    assert re_match("abab", r"(ab)\1");
    assert re_find("a-b-b", r"(\w)-\1") == Option.Some((2, 5));
}

test "a name the pattern does not have traps" traps R0013 {
    var name: str[8] = "z";
    print(re_group(r"(?<a>x)", name));
}

test "backtracking without end traps" traps R0013 {
    let s: str[64] = repeat("a", 40);
    print(re_match(s, r"(a|aa)+\1c"));
}
