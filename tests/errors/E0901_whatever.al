// expect: E0901
// Some operations trap whatever their other operands are: a known 0 divisor, a shift past the width, an index
// past a capacity, a builtin argument outside its domain, a call whose known arguments fail its `requires`.
const PATTERN: str[4] = "(ab";
const NOWHERE: str[8] = "Mars/Sea";
const NO_STEP: i64 = 0;

host fn pay(cents: i64) -> bool limit sum(cents) <= 100;
host fn ping() -> bool limit calls <= 0;

fn half(n: i64) -> i64
    requires n % 2 == 0
{
    return n / 2;
}

fn whatever(x: i64, s: str[16], xs: list[i64; 4], f: f64) -> i64 {
    var y: i64 = x;
    y %= 0;
    let a: i64 = x / 0;
    let b: i64 = x << 64;
    let c: i64 = xs[4];
    let d: list[i64; 4] = xs[1..5];
    let e: i64 = pow(x, -2);
    let h: str[64] = to_base(x, 37);
    let k: str[32] = fixed(f, 21);
    let m: i64 = mul_mod(x, x, 0);
    let n: i64 = div_euclid(x, 0);
    let o: bool = re_match(s, PATTERN);
    let t: str[28] = format_datetime(x, NOWHERE);
    let u: f64 = percentile(xs, 101.0);
    var w: str[2] = "";
    append(mut w, s, "abc");
    print(w);
    for v in windows(xs, 0) {
        print(v);
    }
    for piece in split(s, "") {
        print(piece);
    }
    for i in 0..x step NO_STEP {
        print(i);
    }
    let paid: bool = pay(101);
    let up: bool = ping();
    return y + a + b + c + len(d) + e + len(h) + len(k) + m + n + i64(o) + len(t) + i64(u) + i64(paid)
        + i64(up) + half(3);
}

fn main() {
    print(whatever(1, "a", [1], 1.0));
}
