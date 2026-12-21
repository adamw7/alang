fn main(input: str[1]) {
    print(abs_diff(opaque_i8(i8(100), input), opaque_i8(i8(-100), input)));
    print(abs_diff(opaque_i64(i64.MIN, input), opaque_i64(1, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64, _input: str[1]) -> i64 {
    return x;
}

fn opaque_i8(x: i8, _input: str[1]) -> i8 {
    return x;
}
