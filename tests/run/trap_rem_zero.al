fn main() {
    var x: u8 = 200;
    let zero: u8 = opaque_u8(0);
    print(x);
    x %= zero;
    print(x);
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_u8(x: u8) -> u8 {
    return x;
}
