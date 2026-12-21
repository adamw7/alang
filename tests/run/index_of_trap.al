fn main(input: str[1]) {
    let xs: list[i64; 4] = [1, 2];
    print(index_of(xs, 2, 2));
    print(index_of(opaque_str_2("ab", input), opaque_str_1("b", input), opaque_i64(3, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64, _input: str[1]) -> i64 {
    return x;
}

fn opaque_str_1(x: str[1], _input: str[1]) -> str[1] {
    return x;
}

fn opaque_str_2(x: str[2], _input: str[1]) -> str[2] {
    return x;
}
