fn main() {
    var p: str[16] = "a[b";
    print(glob_match(opaque_str_2("ab"), opaque_str_16(p)));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_str_16(x: str[16]) -> str[16] {
    return x;
}

fn opaque_str_2(x: str[2]) -> str[2] {
    return x;
}
