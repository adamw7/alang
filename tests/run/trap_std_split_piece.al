fn main() {
    let parts: list[str[4]; 8] = split("ab,cdefg,h", opaque_str_1(","));
    print(parts);
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_str_1(x: str[1]) -> str[1] {
    return x;
}
