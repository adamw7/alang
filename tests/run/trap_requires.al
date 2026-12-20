fn half(x: i32) -> i32 requires x % 2 == 0 { return x / 2; }
fn main() { print(half(4)); print(half(opaque_i32(5))); }

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i32(x: i32) -> i32 {
    return x;
}
