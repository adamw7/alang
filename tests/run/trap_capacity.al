fn main() { var xs: list[u8; 2] = [1, 2]; push(mut xs, opaque_u8(3)); print(xs); }

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_u8(x: u8) -> u8 {
    return x;
}
