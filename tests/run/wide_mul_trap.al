fn main() {
    let big: u128 = u128(1) << 127;
    print(big * opaque_u128(u128(2)));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_u128(x: u128) -> u128 {
    return x;
}
