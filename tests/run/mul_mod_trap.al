fn main() {
    print(mul_mod(u32(7), u32(8), u32(5)));
    print(mul_mod(opaque_u32(u32(7)), opaque_u32(u32(8)), opaque_u32(u32(0))));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_u32(x: u32) -> u32 {
    return x;
}
