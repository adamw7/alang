fn main() {
    print(u8("255"));
    print(u8(opaque_str_3("256")));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_str_3(x: str[3]) -> str[3] {
    return x;
}
