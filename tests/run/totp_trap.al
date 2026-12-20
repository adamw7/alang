fn main() {
    print("start");
    print(totp(opaque_str_11("not base32!"), opaque_i64(59)));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64) -> i64 {
    return x;
}

fn opaque_str_11(x: str[11]) -> str[11] {
    return x;
}
