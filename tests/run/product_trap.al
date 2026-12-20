// An integer product that does not fit its type traps, as * does.
fn main() {
    let small: list[u8; 4] = [5, 10, 5];
    print(product(small));
    let big: list[u8; 4] = [5, 10, 6];
    print(product(opaque_list_u8_4(big)));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_list_u8_4(x: list[u8; 4]) -> list[u8; 4] {
    return x;
}
