fn main() { let n: u32 = 32; print(u32(1) << opaque_u32(n)); }

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_u32(x: u32) -> u32 {
    return x;
}
