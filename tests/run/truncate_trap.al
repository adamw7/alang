fn main() {
    print(truncate("hello", u64.MAX, "..."));
    print(truncate(opaque_str_5("hello"), opaque_i64(2), opaque_str_3("...")));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_str_3(x: str[3]) -> str[3] {
    return x;
}

fn opaque_i64(x: i64) -> i64 {
    return x;
}

fn opaque_str_5(x: str[5]) -> str[5] {
    return x;
}
