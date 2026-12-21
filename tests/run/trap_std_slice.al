fn main(input: str[1]) {
    let s: str[8] = "hello";
    print(slice(s, 1, 5));
    print(slice(opaque_str_8(s, input), opaque_i64(4, input), opaque_i64(2, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64, _input: str[1]) -> i64 {
    return x;
}

fn opaque_str_8(x: str[8], _input: str[1]) -> str[8] {
    return x;
}
