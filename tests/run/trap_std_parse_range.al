fn main(input: str[1]) {
    print(u8("255"));
    print(u8(opaque_str_3("256", input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_str_3(x: str[3], _input: str[1]) -> str[3] {
    return x;
}
