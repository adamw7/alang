fn main() {
    let small: i8 = -128;
    print(abs(i8(-127)));
    print(abs(opaque_i8(small)));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i8(x: i8) -> i8 {
    return x;
}
