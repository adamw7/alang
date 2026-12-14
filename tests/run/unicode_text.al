// Unicode: a u32 code point is classed and cased by Unicode 16.0; a u8 byte stays ASCII; strs keep their length.
fn classes(c: u32) -> str[8] {
    var out: str[8] = "";
    if is_alpha(c) {
        push(mut out, 'a');
    }
    if is_digit(c) {
        push(mut out, 'd');
    }
    if is_alnum(c) {
        push(mut out, 'n');
    }
    if is_upper(c) {
        push(mut out, 'U');
    }
    if is_lower(c) {
        push(mut out, 'l');
    }
    if is_space(c) {
        push(mut out, 's');
    }
    if is_punct(c) {
        push(mut out, 'p');
    }
    if is_hex_digit(c) {
        push(mut out, 'x');
    }
    if is_ascii(c) {
        push(mut out, '7');
    }
    return out;
}

fn main() {
    let text: str[64] = "Aé1٣ Ж€ ß!\u{A0}ⓐ中";
    for c in chars(text) {
        var one: str[4] = "";
        push_char(mut one, c);
        print(one, " ", c, " ", classes(c), " ", to_upper(c), " ", to_lower(c));
    }
    print(to_upper("straße, café, ǆ, ꞵ"), " | ", to_lower("ÀÉÎÕÜ ΣΑΣ Ж"));
    // ı (2 bytes) has the uppercase I (1 byte), and K (the Kelvin sign, 3 bytes) the lowercase k: kept, as the length is.
    print(to_upper("ıi"), " ", to_lower("\u{212A}K"), " ", len(to_upper("ıi")));
    print(capitalize("éCOLE"), " ", capitalize("ǆungla"), " ", capitalize(""));
    print(eq_ignore_case("Straße", "STRAßE"), " ", eq_ignore_case("ſ", "S"), " ", eq_ignore_case("Ω", "ω"),
        " ", eq_ignore_case("abc", "abd"), " ", eq_ignore_case("a", "ab"));
    let bad: str[4] = "\xffA\xfe";
    print(to_lower(bad) == "\xffa\xfe", " ", eq_ignore_case(bad, "\xffa\xfe"), " ", eq_ignore_case(bad, "\xfea\xfe"));
    // Bytes stay ASCII: 0xE9 is no letter, and is_alpha('a') is the byte's.
    print(is_alpha(u8(0xE9)), " ", is_alpha('a'), " ", is_alpha('é'), " ", to_upper('é'), " ", is_upper('Ж'));
}

test "classes of code points" {
    assert is_alpha('ж') and is_lower('ж') and to_upper('ж') == 'Ж';
    assert is_digit('٣') and not is_hex_digit('٣');
    assert is_space(u32(0x2003)) and not is_space(u32(0x200B));
    assert is_punct('€') and is_punct('¿') and not is_punct('a');
}

test "eq_ignore_case is Unicode" {
    assert eq_ignore_case("ÉCOLE", "école");
    assert not eq_ignore_case("école", "ecole");
}
