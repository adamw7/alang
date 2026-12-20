fn main() {
    let s: str[8] = "hello";
    print(slice(s, 1, 5));
    print(slice(opaque_str_8(s), opaque_i64(4), opaque_i64(2)));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64) -> i64 {
    return x;
}

fn opaque_str_8(x: str[8]) -> str[8] {
    return x;
}
