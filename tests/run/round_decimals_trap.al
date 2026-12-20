// round(x, decimals) traps on decimals outside 0 to 20.
fn main() {
    let d: i64 = -1;
    print(round(2.5, 20));
    print(round(opaque_f64(2.5), opaque_i64(d)));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64) -> i64 {
    return x;
}

fn opaque_f64(x: f64) -> f64 {
    return x;
}
