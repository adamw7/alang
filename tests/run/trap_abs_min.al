fn main(input: str[1]) {
    let small: i8 = -128;
    print(abs(i8(-127)));
    print(abs(opaque_i8(small, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i8(x: i8, _input: str[1]) -> i8 {
    return x;
}
