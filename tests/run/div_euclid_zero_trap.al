fn main() {
    let m: u16 = 0;
    print(div_euclid(opaque_u16(u16(9)), opaque_u16(m)));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_u16(x: u16) -> u16 {
    return x;
}
