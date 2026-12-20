// swap evaluates both positions before it checks either: the division traps first, on both backends.
fn main() {
    var xs: list[i64; 4] = [1, 2];
    let zero: i64 = 0;
    swap(mut xs, 5, 1 / opaque_i64(zero));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64) -> i64 {
    return x;
}
