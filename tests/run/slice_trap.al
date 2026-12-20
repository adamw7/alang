// A slice past the end traps, as slice() does.
fn main() {
    let xs: list[i64; 4] = [1, 2, 3];
    print(xs[1..]);
    print(xs[opaque_i64(2)..opaque_i64(5)]);
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64) -> i64 {
    return x;
}
