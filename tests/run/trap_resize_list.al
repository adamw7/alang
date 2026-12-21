fn main(input: str[1]) {
    let xs: list[i64; 8] = [1, 2, 3];
    print(list[i64; 2](opaque_list_i64_8(xs, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_list_i64_8(x: list[i64; 8], _input: str[1]) -> list[i64; 8] {
    return x;
}
