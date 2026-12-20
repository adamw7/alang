// Keys that are not constants are counted as the literal is built: a third different one does not fit.
fn main() {
    let x: i64 = opaque_i64(3);
    print("before");
    let s: set[i64; 2] = [x, 1, 2];
    print(s);
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64) -> i64 {
    return x;
}
