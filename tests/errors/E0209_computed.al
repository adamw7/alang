// expect: E0209
// A constant computed by functions is computed when the program is checked: it cannot print, ask the host,
// trap or depend on itself.
host fn rate() -> i64;

const LOUD: i64 = loud(1);
const ASKS: i64 = asks();
const BROKEN: i64 = half(0);
const AGAIN: i64 = again();

fn loud(x: i64) -> i64 {
    print("computing");
    return x;
}

fn asks() -> i64 {
    return rate();
}

fn half(x: i64) -> i64 {
    return 16 / x;
}

fn again() -> i64 {
    return AGAIN + 1;
}

fn total(xs: [i64; 4]) -> i64 {
    return xs[0] + LOUD + ASKS + BROKEN + AGAIN;
}

fn main() {
    print(total([0; 4]));
}
