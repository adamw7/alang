// swap checks both positions against the length, not the capacity.
fn main() {
    var xs: list[i64; 4] = [1, 2];
    swap(mut xs, 0, 1);
    print(xs);
    swap(mut xs, opaque_i64(1), opaque_i64(2));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64) -> i64 {
    return x;
}
