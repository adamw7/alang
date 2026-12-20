fn main() {
    let r: str[6] = replace("abc", opaque_str_1(""), "x");
    print(r);
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_str_1(x: str[1]) -> str[1] {
    return x;
}
