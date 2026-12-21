fn main(input: str[1]) {
    print(pow(i8(-2), 7));
    print(pow(opaque_i8(i8(2), input), opaque_i64(7, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64, _input: str[1]) -> i64 {
    return x;
}

fn opaque_i8(x: i8, _input: str[1]) -> i8 {
    return x;
}
