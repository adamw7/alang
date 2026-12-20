fn main() { let a: u64 = 1; let b: u64 = 2; print(a - opaque_u64(b)); }

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_u64(x: u64) -> u64 {
    return x;
}
