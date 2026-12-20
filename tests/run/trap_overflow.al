fn main() { let x: i32 = 2147483647; print("before"); let y: i32 = x + opaque_i32(1); print(y); }

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i32(x: i32) -> i32 {
    return x;
}
