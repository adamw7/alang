// re_captures(s, pattern) gives the text of a match and of each group; re_find(s, pattern, from) finds the matches
// after the first; (?:...) groups without capturing.
fn key_value(line: str[64]) -> str[64] {
    let m: Option<list[str[32]; 3]> = re_captures(line, r"^\s*(\w+)\s*=\s*(\d+)\s*$");
    var out: str[64] = "";
    if let Option.Some(parts) = m {
        append(mut out, parts[1], " -> ", parts[2]);
    } else {
        append(mut out, "no match");
    }
    return out;
}

// Every match of a pattern in s, as start..end, looking again after each one.
fn every_number(s: str[64]) -> list[str[16]; 8] {
    var out: list[str[16]; 8] = [];
    var at: i64 = 0;
    while let Option.Some((a, b)) = re_find(s, r"\d+", at) limit 64 {
        if len(out) == cap(out) {
            break;
        }
        push(mut out, str[16](s[a..b]));
        at = b;
    }
    return out;
}

// Each part in a function of its own, so that their al_re states are never on the stack at once.
fn main() {
    basics();
    groups();
    same_match();
    held_in_variables();
    finding();
    options();
}

fn basics() {
    print(key_value("width = 42"), " | ", key_value("  depth=7 "), " | ", key_value("width = x"));
    let date: Option<list[str[10]; 4]> = re_captures("due 2026-12-12.", r"(\d{4})-(\d\d)-(\d\d)");
    print(date);
    let none: Option<list[str[10]; 4]> = re_captures("no date", r"(\d{4})-(\d\d)-(\d\d)");
    print(none);
    // Element 0 alone when the pattern has no group.
    let whole: Option<list[str[8]; 1]> = re_captures("abc123", r"\d+");
    print(whole);
}

fn groups() {
    // A group that took no part is "", and a repeated group keeps what its last iteration matched.
    let opt: Option<list[str[8]; 3]> = re_captures("ac", "a(b)?(c)");
    let rep: Option<list[str[8]; 2]> = re_captures("abcd", "(\\w)+");
    let alt: Option<list[str[8]; 3]> = re_captures("xb", "x(?:(a)|(b))");
    let nested: Option<list[str[8]; 5]> = re_captures("ab12", "((a)(b))(\\d+)");
    print(opt, " ", rep, " ", alt, " ", nested);
}

fn same_match() {
    // The same match as re_find: the left alternative first, each repetition as long as it can be.
    let left: Option<list[str[8]; 2]> = re_captures("ab", "(a|ab)");
    let empty: Option<list[str[8]; 2]> = re_captures("a", "(|a)*");
    let loop2: Option<list[str[8]; 2]> = re_captures("ab", "(a*|b)*");
    let empties: Option<list[str[8]; 3]> = re_captures("b", "(a*)(b?)");
    print(left, " ", empty, " ", loop2, " ", empties, " ", re_find("ab", "(a*|b)*"));
}

fn held_in_variables() {
    // A pattern held in a variable, from a position on.
    var p: str[32] = "([a-z]+)@([a-z]+)";
    let mail: Option<list[str[16]; 3]> = re_captures("to: ann@example and bo@test", p, 16);
    print(mail);
    clear(mut p);
    append(mut p, "(?:x|y)(z)");
    let nz: Option<list[str[4]; 2]> = re_captures("ayz", p);
    print(nz);
}

fn finding() {
    print(every_number("a1 b22 c333 d"), " ", every_number(""));
    print(re_find("abab", "ab", 1), " ", re_find("abab", "^ab", 1), " ", re_find("ab", "x*", 2), " ", re_find("ab", "b", 2));
    let big: u8 = 3;
    print(re_find("abcabc", "c", big));
}

fn options() {
    print(parse_port("8080"), " ", parse_port("80x"), " ", parse_port("70000"));
    let r: Result<i64, str[16]> = ok_or(parse_i64("12"), "bad");
    let e: Result<i64, str[16]> = ok_or(parse_i64("1x"), "bad");
    print(r, " ", e, " ", ok(r), " ", ok(e));
    // The value and the error widen to the Result they are stored in.
    let name: Option<str[4]> = Option.Some("ann");
    let wide: Result<str[16], str[32]> = ok_or(name, "nobody");
    let nothing: Option<i64> = Option.None;
    print(wide, " ", ok_or(nothing, 5));
    let back: Option<str[32]> = ok(wide);
    print(back);
}

// ? passes on the error ok_or gives, and the Option.None that ok gives.
fn parse_port(s: str[8]) -> Result<i64, str[32]> {
    let n: i64 = ok_or(parse_i64(s), "not a number")?;
    if n > 65535 {
        return Result.Err("out of range");
    }
    return Result.Ok(n);
}

fn first_ok(s: str[8]) -> Option<i64> {
    let n: i64 = ok(parse_port(s))?;
    return Option.Some(n * 2);
}

test "captures" {
    let m: Option<list[str[8]; 3]> = re_captures("k=v", "(\\w)=(\\w)");
    assert m == Option.Some(["k=v", "k", "v"]);
    assert first_ok("21") == Option.Some(42);
    assert first_ok("x") == Option.None;
}

test "a list too short for the groups traps" traps R0004 {
    let p: str[8] = "(a)(b)";
    let m: Option<list[str[8]; 2]> = re_captures("ab", p);
    print(m);
}

test "a piece too long for its str traps" traps R0004 {
    let m: Option<list[str[2]; 2]> = re_captures("aaaa", "(a+)");
    print(m);
}

test "a start past the end traps" traps R0003 {
    print(re_find("ab", "a", 3));
}

test "ten groups are fine" {
    let p: str[32] = "(a)(a)(a)(a)(a)(a)(a)(a)(a)(a)";
    let m: Option<list[str[16]; 12]> = re_captures("aaaaaaaaaa", p);
    assert m != Option.None;
}

test "thirty-three groups are too many" traps R0013 {
    let p: str[128] = repeat("(a)", 33);
    let s: str[64] = repeat("a", 33);
    let m: Option<list[str[8]; 40]> = re_captures(s, p);
    print(m);
}
