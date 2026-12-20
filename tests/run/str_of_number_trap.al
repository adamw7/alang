// The text of a number that does not fit the str traps.
fn main() {
    print(str[3](999));
    print(str[3](opaque_i64(-999)));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64) -> i64 {
    return x;
}
