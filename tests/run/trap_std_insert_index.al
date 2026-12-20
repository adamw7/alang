fn main() {
    var xs: list[i64; 4] = [1, 2];
    insert(mut xs, 2, 3);
    insert(mut xs, opaque_i64(4), opaque_i64(5));
    print(xs);
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64) -> i64 {
    return x;
}
