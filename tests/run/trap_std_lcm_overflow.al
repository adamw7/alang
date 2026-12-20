fn main() {
    print(lcm(u32(65536), u32(65535)));
    print(lcm(opaque_u32(u32(65536)), opaque_u32(u32(65537))));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_u32(x: u32) -> u32 {
    return x;
}
