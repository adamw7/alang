// expect: E0901
// A loop whose condition is always true and that nothing leaves runs until its limit traps (R0008).
fn spin() -> i64 {
    var i: i64 = 0;
    while true limit 100 {
        i += 1;
    }
    return i;
}

fn drain() -> i64 {
    var n: i64 = 0;
    while let Option.Some(x) = Option.Some(n) limit 10 {
        n = x + 1;
    }
    return n;
}

fn main() {
    print(spin(), drain());
}
