fn main() {
    let ns: str[36] = "not a uuid";
    print(uuid_v5(opaque_str_36(ns), opaque_str_1("x")));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_str_1(x: str[1]) -> str[1] {
    return x;
}

fn opaque_str_36(x: str[36]) -> str[36] {
    return x;
}
