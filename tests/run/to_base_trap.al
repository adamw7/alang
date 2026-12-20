// A base outside 2 to 36 traps.
fn main() {
    print(to_base(10, 16));
    let base: i64 = 37;
    print(to_base(opaque_i64(10), opaque_i64(base)));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64) -> i64 {
    return x;
}
