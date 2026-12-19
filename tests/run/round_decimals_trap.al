// round(x, decimals) traps on decimals outside 0 to 20.
fn main() {
    let d: i64 = -1;
    print(round(2.5, 20));
    print(round(2.5, d));
}
