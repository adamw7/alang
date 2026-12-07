// parse_decimal, format_decimal, div_round and allocate: whole numbers of cents, exact, without floats.
fn main() {
    print(parse_decimal("19.99", 2), " ", parse_decimal("-0.5", 2), " ", parse_decimal("+7", 2), " ", parse_decimal("0", 0));
    print(parse_decimal(".25", 2), " ", parse_decimal("3.", 2), " ", parse_decimal("1.500", 2), " ", parse_decimal("007.10", 3));
    print(parse_decimal("1.005", 2), " ", parse_decimal("", 2), " ", parse_decimal(".", 2), " ", parse_decimal("-", 2));
    print(parse_decimal(" 1", 2), " ", parse_decimal("1,000", 2), " ", parse_decimal("1.2.3", 2), " ", parse_decimal("1e3", 2));
    print(parse_decimal("9223372036854775807", 0), " ", parse_decimal("9223372036854775808", 0), " ", parse_decimal("-9223372036854775808", 0));
    print(parse_decimal("92233720368547758.07", 2), " ", parse_decimal("92233720368547758.08", 2), " ", parse_decimal("-9.223372036854775808", 18));
    print(parse_decimal("1", 18), " ", parse_decimal("10", 18), " ", parse_decimal("0.000000000000000001", 18), " ", parse_decimal(r"-0", 2));
    print(format_decimal(1999, 2), " ", format_decimal(-5, 2), " ", format_decimal(42, 0), " ", format_decimal(0, 3), " ", format_decimal(-1, 1));
    print(format_decimal(i64.MIN, 18), " ", format_decimal(i64.MAX, 2), " ", format_decimal(u64.MAX, 4), " ", format_decimal(i8(-128), u8(1)));
    let price: str[16] = format_decimal(123456, 2);
    print(price, " ", len(price), " ", pad_left(format_decimal(5, 2), 8, ' '), "|");
    var line: str[32] = "";
    append(mut line, "total: ", format_decimal(unwrap_or(parse_decimal("12.5", 2), 0) * 3, 2));
    print(line);
    print(div_round(7, 2), " ", div_round(-7, 2), " ", div_round(7, -2), " ", div_round(-7, -2), " ", div_round(5, 3), " ", div_round(4, 3));
    print(div_round(10, 4), " ", div_round(-10, 4), " ", div_round(1, 3), " ", div_round(0, 5), " ", div_round(u8(255), u8(2)), " ", div_round(u8(254), u8(255)));
    print(div_round(i64.MAX, 2), " ", div_round(i64.MIN, 2), " ", div_round(i64.MIN, i64.MIN), " ", div_round(i64.MAX, i64.MIN), " ", div_round(u64.MAX, u64.MAX - 1));
    print(div_round(i8(-128), i8(3)), " ", div_round(i64.MIN + 1, i64.MIN), " ", div_round(-1, i64.MIN));
    let shares: list[i64; 3] = allocate(1000, [1, 1, 1]);
    print(shares, " ", allocate(100, [50, 30, 20]), " ", allocate(-1000, [1, 1, 1]), " ", allocate(10, [1, 0, 2]));
    let weights: list[i64; 8] = [3, 3, 3, 1];
    let parts: list[i64; 8] = allocate(10, weights);
    print(parts, " ", len(parts), " ", cap(parts), " ", sum(parts));
    print(allocate(i64.MAX, [i64.MAX]), " ", allocate(i64.MIN, [1, 1]), " ", allocate(i64.MIN, [3, 1]), " ", allocate(0, [5, 5]));
    print(allocate(i64.MAX, [i64.MAX - 1, 1]), " ", allocate(7, [0, 0, 1]), " ", allocate(2, [1, 1, 1, 1]), " ", allocate(1, [2, 3, 3]));
    let arr: [i64; 2] = [1, 2];
    print(allocate(100, arr));
}

test "a round trip through text" {
    for s in ["0.01", "19.99", "-1234.50", "100.00"] {
        let cents: i64 = unwrap_or(parse_decimal(s, 2), -1);
        let text: str[16] = format_decimal(cents, 2);
        assert text == s;
    }
}

test "the parts add up, each within 1 of its share" {
    let weights: list[i64; 8] = [7, 13, 1, 1, 19, 2];
    let parts: list[i64; 8] = allocate(9999, weights);
    assert sum(parts) == 9999;
    for i, w in weights {
        assert abs(parts[i] * 43 - 9999 * w) < 43;
    }
}

test "decimals out of range trap" traps R0013 {
    assert is_none(parse_decimal("1", 19));
}
