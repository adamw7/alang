fn main(input: str[1]) {
    print(truncate("hello", u64.MAX, "..."));
    print(truncate(opaque_str_5("hello", input), opaque_i64(2, input), opaque_str_3("...", input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_str_3(x: str[3], _input: str[1]) -> str[3] {
    return x;
}

fn opaque_i64(x: i64, _input: str[1]) -> i64 {
    return x;
}

fn opaque_str_5(x: str[5], _input: str[1]) -> str[5] {
    return x;
}
