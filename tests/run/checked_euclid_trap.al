fn main() {
    print(div_euclid(i8(-128), i8(2)));
    print(div_euclid(opaque_i8(i8(-128)), opaque_i8(i8(-1))));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i8(x: i8) -> i8 {
    return x;
}
