fn main(input: str[1]) {
    let r: str[6] = replace(opaque_str_5("a.b.c", input), opaque_str_1(".", input), opaque_str_2("::", input));
    print(r);
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_str_2(x: str[2], _input: str[1]) -> str[2] {
    return x;
}

fn opaque_str_1(x: str[1], _input: str[1]) -> str[1] {
    return x;
}

fn opaque_str_5(x: str[5], _input: str[1]) -> str[5] {
    return x;
}
