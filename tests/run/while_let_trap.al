// A while let that keeps matching past its limit traps.
fn main() {
    var n: i64 = 0;
    while let Option.Some(x) = opaque_option_i64(Option.Some(n)) limit 3 {
        n = x + 1;
    }
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_option_i64(x: Option<i64>) -> Option<i64> {
    return x;
}
