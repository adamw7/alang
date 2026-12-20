fn main() {
    let pattern: str[4] = "";
    print(count(opaque_str_3("abc"), opaque_str_4(pattern)));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_str_4(x: str[4]) -> str[4] {
    return x;
}

fn opaque_str_3(x: str[3]) -> str[3] {
    return x;
}
