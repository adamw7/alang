// repeat traps on a count below 0, before it writes anything.
fn main() {
    let n: i64 = -1;
    print("before");
    print("x", repeat(opaque_str_2("ab"), opaque_i64(n)));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64) -> i64 {
    return x;
}

fn opaque_str_2(x: str[2]) -> str[2] {
    return x;
}
