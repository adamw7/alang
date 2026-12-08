// i128 and u128: arithmetic, bits, conversions, text, ordering and patterns, alike in both backends.
const BIG: u128 = 340282366920938463463374607431768211455;

struct Account {
    id: u128,
    balance: i128,
}

fn fact(n: i64) -> u128 {
    var r: u128 = 1;
    for i in 1..=n {
        r *= u128(i);
    }
    return r;
}

fn main() {
    more();
    let a: i128 = i128.MAX;
    let b: i128 = i128.MIN;
    print(a, " ", b, " ", u128.MAX == BIG);
    print(fact(30), " ", fact(34));
    let x: i128 = -170141183460469231731687303715884105728 + 1;
    print(x / 7, " ", x % 7, " ", -x >> 100, " ", i64(1) << i128(3), " ", x < i128(0));
}

fn more() {
    let m: u128 = u128(u64.MAX) * u128(u64.MAX);
    print(m, " ", m >> 64, " ", m & u128(u64.MAX), " ", ~u128(0) == u128.MAX);
    print(i128(3.9e30), " ", f64(u128.MAX), " ", i64(i128(-5)), " ", u8(u128(200)));
    print(min(i128(3), i128(-2)), " ", max(u128(1), u128(9)), " ", abs(i128(-77)));
    var xs: list[i128; 4] = [i128(5), i128(-1), i128(3)];
    sort(mut xs);
    print(xs, " ", contains(xs, i128(3)), " ", str[48](u128.MAX), " ", i128("-123456789012345678901234567890"));
    let acct: Account = Account(id: u128(42) << 100, balance: -1);
    print(acct);
    print(to_json(acct));
    match i128(7) {
        0 => { print("zero"); }
        1..=9 => { print("digit"); }
        _ => { print("big"); }
    }
}
