fn main() {
    print(format_decimal(5, u8(18)));
    print(format_decimal(opaque_i64(5), opaque_i64(-1)));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64) -> i64 {
    return x;
}
