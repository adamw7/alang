fn main() {
    print(i64(opaque_str_26("99999999999999999999999999")));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_str_26(x: str[26]) -> str[26] {
    return x;
}
