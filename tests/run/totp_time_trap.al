fn main() {
    print(totp(opaque_str_8("GEZDGNBV"), opaque_i64(-1)));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64) -> i64 {
    return x;
}

fn opaque_str_8(x: str[8]) -> str[8] {
    return x;
}
