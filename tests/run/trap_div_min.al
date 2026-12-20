fn main() { let a: i32 = -2147483648; let b: i32 = -1; print(a / opaque_i32(b)); }

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i32(x: i32) -> i32 {
    return x;
}
