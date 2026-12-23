fn main(input: str[1]) {
    print(div_ceil(7, 2));
    print(div_ceil(opaque(7, input), opaque(0, input)));
}

// Its result is known only when the program runs, so the trap above is not an error (E0901).
fn opaque(x: i64, _input: str[1]) -> i64 {
    return x;
}
