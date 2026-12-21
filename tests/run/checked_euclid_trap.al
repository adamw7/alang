fn main(input: str[1]) {
    print(div_euclid(i8(-128), i8(2)));
    print(div_euclid(opaque_i8(i8(-128), input), opaque_i8(i8(-1), input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i8(x: i8, _input: str[1]) -> i8 {
    return x;
}
