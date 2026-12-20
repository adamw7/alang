fn main() {
    let r: str[6] = replace(opaque_str_5("a.b.c"), opaque_str_1("."), opaque_str_2("::"));
    print(r);
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_str_2(x: str[2]) -> str[2] {
    return x;
}

fn opaque_str_1(x: str[1]) -> str[1] {
    return x;
}

fn opaque_str_5(x: str[5]) -> str[5] {
    return x;
}
