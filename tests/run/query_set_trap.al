fn main() {
    let u: str[32] = "/relative?q=1";
    print(query_set(opaque_str_32(u), opaque_str_1("q"), opaque_str_1("2")));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_str_1(x: str[1]) -> str[1] {
    return x;
}

fn opaque_str_32(x: str[32]) -> str[32] {
    return x;
}
