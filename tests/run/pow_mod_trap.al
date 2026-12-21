fn main(input: str[1]) {
    print(pow_mod(2, 5, 3));
    print(pow_mod(opaque_i64(2, input), opaque_i64(-1, input), opaque_i64(3, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64, _input: str[1]) -> i64 {
    return x;
}
