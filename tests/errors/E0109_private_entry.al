// expect: E0109
// A tool, a host fn and main are reached from outside the program: none of them can be `priv`.
priv host fn price(item: str[16]) -> i64;

/// Doubles a number.
priv tool fn double(x: i64) -> i64 {
    return 2 * x + price("tea");
}

priv fn main() {
    print(double(2));
}
