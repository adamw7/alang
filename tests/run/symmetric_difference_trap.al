// A symmetric difference that does not fit in the capacity of the first set traps.
fn main() {
    let a: set[i64; 2] = [1, 2];
    let b: set[i64; 4] = [2, 3, 4];
    print(symmetric_difference(b, a));
    print(symmetric_difference(opaque_set_i64_2(a), opaque_set_i64_4(b)));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_set_i64_4(x: set[i64; 4]) -> set[i64; 4] {
    return x;
}

fn opaque_set_i64_2(x: set[i64; 2]) -> set[i64; 2] {
    return x;
}
