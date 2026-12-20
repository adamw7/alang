fn main() {
    let n: i32 = -2;
    print(pow(opaque_i64(10), opaque_i32(n)));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i32(x: i32) -> i32 {
    return x;
}

fn opaque_i64(x: i64) -> i64 {
    return x;
}
