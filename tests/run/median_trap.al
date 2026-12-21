fn main(input: str[1]) {
    let xs: list[i64; 3] = [];
    print(median([1]));
    print(median(opaque_list_i64_3(xs, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_list_i64_3(x: list[i64; 3], _input: str[1]) -> list[i64; 3] {
    return x;
}
