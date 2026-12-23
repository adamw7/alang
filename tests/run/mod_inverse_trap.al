fn main(input: str[1]) {
    print(mod_inverse(u32(3), u32(7)));
    print(mod_inverse(opaque(-3, input), opaque(-7, input)));
}

// Its result is known only when the program runs, so the trap above is not an error (E0901).
fn opaque(x: i64, _input: str[1]) -> i64 {
    return x;
}
