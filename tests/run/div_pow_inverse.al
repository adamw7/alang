// div_ceil, checked_div, checked_pow and mod_inverse, at the edges of the integer types.
fn main() {
    print(div_ceil(7, 2), " ", div_ceil(-7, 2), " ", div_ceil(7, -2), " ", div_ceil(-7, -2), " ", div_ceil(8, 2), " ", div_ceil(0, 5));
    print(div_ceil(u8(255), u8(2)), " ", div_ceil(u8(1), u8(255)), " ", div_ceil(i8(-128), i8(3)), " ", div_ceil(i8(-128), i8(-127)));
    print(div_ceil(i64.MAX, 2), " ", div_ceil(i64.MIN, i64.MAX), " ", div_ceil(i64.MAX, i64.MIN), " ", div_ceil(u64.MAX, u64(2)), " ", div_ceil(i64.MAX, -1));
    let pages: u16 = div_ceil(1001, 100);
    print(pages);

    print(checked_div(7, 2), " ", checked_div(-7, 2), " ", checked_div(7, 0), " ", checked_div(i64.MIN, -1), " ", checked_div(i64.MIN, 1));
    print(checked_div(i8(-128), -1), " ", checked_div(i8(-127), -1), " ", checked_div(u64.MAX, 3), " ", checked_div(u8(3), 0));
    let q: Option<u8> = checked_div(200, 7);
    print(q);

    print(checked_pow(2, 62), " ", checked_pow(2, 63), " ", checked_pow(-2, 63), " ", checked_pow(-2, 64), " ", checked_pow(3, -1));
    print(checked_pow(u8(2), 7), " ", checked_pow(u8(2), 8), " ", checked_pow(i8(-2), 7), " ", checked_pow(u64(2), 63), " ", checked_pow(u64(2), 64));
    print(checked_pow(0, 0), " ", checked_pow(0, 9), " ", checked_pow(1, u64.MAX), " ", checked_pow(-1, u64.MAX), " ", checked_pow(2, u64.MAX));
    print(checked_pow(1, -1), " ", checked_pow(i32(46341), 2), " ", checked_pow(i32(46340), 2));
    let p: Option<u16> = checked_pow(4, i8(7));
    print(p);

    print(mod_inverse(3, 7), " ", mod_inverse(-3, 7), " ", mod_inverse(2, 4), " ", mod_inverse(0, 5), " ", mod_inverse(0, 1), " ", mod_inverse(9, 1));
    print(mod_inverse(i64.MIN, i64.MAX), " ", mod_inverse(i64.MAX - 1, i64.MAX), " ", mod_inverse(u64.MAX - 1, u64.MAX), " ", mod_inverse(u64(3), u64.MAX));
    print(mod_inverse(i8(-128), i8(127)), " ", mod_inverse(u8(254), u8(255)), " ", mod_inverse(12345, 1000000007));
}

test "div_ceil is the smallest q with q * b >= a" {
    for a in -30..=30 {
        for b in 1..=9 {
            let q: i64 = div_ceil(a, b);
            assert q * b >= a and (q - 1) * b < a;
            assert div_ceil(a, -b) == -div_euclid(a, b);
        }
    }
}

test "an inverse exists exactly when the two share no factor" {
    for m in 1..=40 {
        for a in -40..=40 {
            match mod_inverse(a, m) {
                Option.Some(x) => {
                    assert 0 <= x and x < m;
                    assert mul_mod(a, x, m) == 1 % m;
                }
                Option.None => { assert gcd(a, m) != 1; }
            }
        }
    }
}

test "div_ceil by zero traps" traps R0002 {
    div_ceil(3, 0);
}

test "div_ceil of the smallest by -1 does not fit" traps R0001 {
    div_ceil(i64.MIN, -1);
}
