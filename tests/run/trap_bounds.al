fn main() { var xs: list[i32; 8] = [1, 2]; print(xs[opaque_i64(2)]); }

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64) -> i64 {
    return x;
}
