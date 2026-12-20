fn main() {
    let x: u16 = 7;
    print(clamp(opaque_u16(x), opaque_u16(10), opaque_u16(2)));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_u16(x: u16) -> u16 {
    return x;
}
