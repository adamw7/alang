fn main(input: str[1]) {
    print(i64(opaque_str_26("99999999999999999999999999", input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_str_26(x: str[26], _input: str[1]) -> str[26] {
    return x;
}
