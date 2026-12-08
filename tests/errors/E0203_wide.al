// expect: E0203 E0805
// i128 and u128 have the operators, conversions, printing and ordering; the rest of the math, and loops, take i64.
host fn pay(cents: i128) -> bool limit sum(cents) <= 100;

struct Big {
    n: u128,
}

fn main() {
    let a: i128 = 5;
    let xs: list[i128; 4] = [a, a];
    print(sum(xs), gcd(a, a), pow(a, 2));
    for i in 0..a {
        print(i);
    }
    print(xs[a]);
    let b: Option<Big> = from_json("{\"n\": 1}");
    print(b, pay(a));
}
