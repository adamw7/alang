fn main() {
    print(abs_diff(opaque_i8(i8(100)), opaque_i8(i8(-100))));
    print(abs_diff(opaque_i64(i64.MIN), opaque_i64(1)));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64) -> i64 {
    return x;
}

fn opaque_i8(x: i8) -> i8 {
    return x;
}
