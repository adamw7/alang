fn main() {
    let long: str[64] = "far too long";
    let short: str[4] = str[4](opaque_str_64(long));
    print(short);
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_str_64(x: str[64]) -> str[64] {
    return x;
}
