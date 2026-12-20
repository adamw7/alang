fn main() {
    let xs: list[i64; 4] = [1, 2];
    print(index_of(xs, 2, 2));
    print(index_of(opaque_str_2("ab"), opaque_str_1("b"), opaque_i64(3)));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64) -> i64 {
    return x;
}

fn opaque_str_1(x: str[1]) -> str[1] {
    return x;
}

fn opaque_str_2(x: str[2]) -> str[2] {
    return x;
}
