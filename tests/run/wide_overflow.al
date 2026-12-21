// An i128 product past the type's range traps, as a narrower one does.
fn square(x: i128) -> i128 {
    return x * x;
}

fn main(input: str[1]) {
    print(square(opaque_i128(i128(9223372036854775807) * 2, input)));
    print(square(opaque_i128(i128.MAX / 1000, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i128(x: i128, _input: str[1]) -> i128 {
    return x;
}
