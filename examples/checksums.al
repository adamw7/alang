// Check digits and checksums, the small functions that guard every account number and download. The
// CRC-32 table is a `const` computed by a function once, when the program is checked, so each byte then
// costs one lookup instead of eight shifts; the tests hold it to the bit-by-bit version and to the
// built-in `crc32`. The validators answer with what is wrong and where, never with a trap: an IBAN of
// 34 digits is reduced mod 97 a digit at a time, so no intermediate number can overflow.

const IBAN_MIN: i64 = 15;
const IBAN_MAX: i64 = 34;

enum Check {
    Valid,
    /// The number of digits (or characters) found, when that many cannot be right.
    BadLength(i64),
    /// The position, counted from 0, of a character that cannot appear there.
    BadChar(i64),
    WrongCheckDigit,
}

// One step of the reflected CRC-32 (polynomial 0xEDB88320) for one bit.
fn crc_bit(c: u32) -> u32 {
    if (c & 1) != 0 {
        return (c >> 1) ^ 0xEDB88320;
    }
    return c >> 1;
}

fn crc_table() -> [u32; 256] {
    var t: [u32; 256] = [0; 256];
    for i in 0..256 {
        var c: u32 = u32(i);
        for _ in 0..8 {
            c = crc_bit(c);
        }
        t[i] = c;
    }
    return t;
}

const CRC_TABLE: [u32; 256] = crc_table();

fn crc_fast(data: str[_]) -> u32 {
    var c: u32 = 0xFFFFFFFF;
    for b in data {
        c = CRC_TABLE[i64((c ^ u32(b)) & 0xFF)] ^ (c >> 8);
    }
    return ~c;
}

fn crc_slow(data: str[_]) -> u32 {
    var c: u32 = 0xFFFFFFFF;
    for b in data {
        c = c ^ u32(b);
        for _ in 0..8 {
            c = crc_bit(c);
        }
    }
    return ~c;
}

/// The CRC-32 of the text (as zip, gzip and PNG compute it), as 8 lowercase hex digits.
tool fn crc32_hex(data: str[4096]) -> str[8] {
    return pad_left(to_base(crc_fast(data), 16), 8, '0');
}

// The digits of s, skipping spaces and dashes; the position of anything else is an error.
fn digits_of(s: str[64]) -> Result<list[i64; 64], i64> {
    var out: list[i64; 64] = [];
    for i, c in s {
        if is_digit(c) {
            push(mut out, i64(c - '0'));
        } else if c != ' ' and c != '-' {
            return Result.Err(i);
        }
    }
    return Result.Ok(out);
}

/// Checks a payment card number with the Luhn algorithm; spaces and dashes are ignored.
tool fn check_card(number: str[64]) -> Check {
    var ds: list[i64; 64] = [];
    match digits_of(number) {
        Result.Ok(d) => { ds = d; }
        Result.Err(at) => { return Check.BadChar(at); }
    }
    if len(ds) < 12 or len(ds) > 19 {
        return Check.BadLength(len(ds));
    }
    var total: i64 = 0;
    for i, d in ds {
        // Every second digit, counting from the check digit at the right, is doubled.
        if (len(ds) - 1 - i) % 2 == 1 {
            total += if d * 2 > 9 then d * 2 - 9 else d * 2;
        } else {
            total += d;
        }
    }
    return if total % 10 == 0 then Check.Valid else Check.WrongCheckDigit;
}

/// Checks an ISBN-13; spaces and dashes are ignored.
tool fn check_isbn(isbn: str[64]) -> Check {
    var ds: list[i64; 64] = [];
    match digits_of(isbn) {
        Result.Ok(d) => { ds = d; }
        Result.Err(at) => { return Check.BadChar(at); }
    }
    if len(ds) != 13 {
        return Check.BadLength(len(ds));
    }
    var total: i64 = 0;
    for i, d in ds {
        total += if i % 2 == 0 then d else 3 * d;
    }
    return if total % 10 == 0 then Check.Valid else Check.WrongCheckDigit;
}

/// Checks an IBAN (international bank account number) by its two check digits; spaces are ignored and
/// letters may be in either case.
tool fn check_iban(iban: str[64]) -> Check {
    var compact: str[64] = "";
    for i, c in iban {
        if is_alnum(c) {
            push(mut compact, to_upper(c));
        } else if c != ' ' {
            return Check.BadChar(i);
        }
    }
    let n: i64 = len(compact);
    if n < IBAN_MIN or n > IBAN_MAX {
        return Check.BadLength(n);
    }
    // A two-letter country, then two check digits.
    if not (is_alpha(compact[0]) and is_alpha(compact[1])) {
        return Check.BadChar(0);
    }
    if not (is_digit(compact[2]) and is_digit(compact[3])) {
        return Check.BadChar(2);
    }
    // The first four characters go to the end, each letter becomes two digits (A = 10 ... Z = 35), and
    // the whole number must leave 1 when divided by 97. The remainder stays below 97, so r * 100 + 35
    // never comes near overflowing.
    var r: i64 = 0;
    for k in 0..n {
        let c: u8 = compact[(k + 4) % n];
        if is_digit(c) {
            r = (r * 10 + i64(c - '0')) % 97;
        } else {
            r = (r * 100 + i64(c - 'A') + 10) % 97;
        }
    }
    return if r == 1 then Check.Valid else Check.WrongCheckDigit;
}

fn main() {
    print("crc32(\"The quick brown fox jumps over the lazy dog\") = ", crc32_hex("The quick brown fox jumps over the lazy dog"));
    print("card 4111 1111 1111 1111: ", check_card("4111 1111 1111 1111"));
    print("card 4111 1111 1111 1112: ", check_card("4111 1111 1111 1112"));
    print("ISBN 978-0-306-40615-7:   ", check_isbn("978-0-306-40615-7"));
    print("IBAN GB82 WEST 1234 5698 7654 32: ", check_iban("GB82 WEST 1234 5698 7654 32"));
    print("IBAN GB82 WEST 1234 5698 7654 23: ", check_iban("GB82 WEST 1234 5698 7654 23"));
    print("IBAN GB82-WEST: ", check_iban("GB82-WEST"));
}

test "the table matches the bit-by-bit CRC and the built-in one" {
    let samples: [str[64]; 5] = ["", "a", "123456789", "The quick brown fox jumps over the lazy dog", "\u{00e9}t\u{00e9}"];
    for s in samples {
        assert_eq(crc_fast(s), crc_slow(s));
        assert_eq(crc_fast(s), crc32(s));
    }
    // The check value every CRC-32 implementation publishes.
    assert crc32_hex("123456789") == "cbf43926";
    assert crc32_hex("") == "00000000";
}

test "one changed byte always changes the CRC" {
    var s: str[64] = "an ordinary line of text, sixty-four bytes long or close to it";
    let before: u32 = crc_fast(s);
    for i in 0..len(s) {
        let saved: u8 = s[i];
        for bit in 0..8 {
            let one: u8 = 1;
            s[i] = saved ^ (one << u8(bit));
            assert crc_fast(s) != before;
        }
        s[i] = saved;
    }
}

test "cards" {
    assert check_card("4111-1111-1111-1111") == Check.Valid;
    assert check_card("5555 5555 5555 4444") == Check.Valid;
    assert check_card("3782 822463 10005") == Check.Valid;
    assert check_card("4111 1111 1111 1112") == Check.WrongCheckDigit;
    assert check_card("4111 1111 1111 111x") == Check.BadChar(18);
    assert check_card("42") == Check.BadLength(2);
}

test "ISBNs" {
    assert check_isbn("978 0 306 40615 7") == Check.Valid;
    assert check_isbn("978-0-306-40615-8") == Check.WrongCheckDigit;
    assert check_isbn("0-306-40615-2") == Check.BadLength(10);
}

test "IBANs, and every single wrong digit is caught" {
    assert check_iban("DE89 3704 0044 0532 0130 00") == Check.Valid;
    assert check_iban("gb82west12345698765432") == Check.Valid;
    assert check_iban("GB82 WEST 1234 5698 7654 3") == Check.WrongCheckDigit;
    assert check_iban("1B82 WEST 1234 5698 7654 32") == Check.BadChar(0);
    assert check_iban("GB82 WEST") == Check.BadLength(8);
    var iban: str[64] = "DE89370400440532013000";
    for i in 2..len(iban) {
        let saved: u8 = iban[i];
        for d in "0123456789" {
            if d != saved {
                iban[i] = d;
                assert check_iban(iban) != Check.Valid;
            }
        }
        iban[i] = saved;
    }
}
