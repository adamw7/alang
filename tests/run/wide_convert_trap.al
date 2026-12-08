// A u128 that does not fit in an i64 traps on conversion, naming the value.
fn main() {
    let big: u128 = u128(u64.MAX) + 5;
    print(big);
    print(i64(big));
}
