fn main(input: str[1]) {
    print(format_decimal(5, u8(18)));
    print(format_decimal(opaque_i64(5, input), opaque_i64(-1, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64, _input: str[1]) -> i64 {
    return x;
}
