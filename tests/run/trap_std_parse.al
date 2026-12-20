fn main() {
    print(i64("-42"));
    print(i32(opaque_str_4("4x2\n")));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_str_4(x: str[4]) -> str[4] {
    return x;
}
