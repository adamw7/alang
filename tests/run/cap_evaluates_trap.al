// cap() takes its value from the type, but its argument is evaluated, as every argument is: an index out of bounds
// traps in the interpreter as it does in C, and so does a missing key.
fn main() {
    let rows: list[str[8]; 2] = ["ab"];
    print(cap(rows[0]), " ", cap(rows));
    print(cap(rows[opaque_i64(1)]));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64) -> i64 {
    return x;
}
