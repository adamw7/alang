fn main(input: str[1]) {
    let r: str[6] = replace("abc", opaque_str_1("", input), "x");
    print(r);
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_str_1(x: str[1], _input: str[1]) -> str[1] {
    return x;
}
