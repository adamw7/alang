fn main(input: str[1]) {
    var xs: list[i64; 4] = [1, 2];
    let a: i64 = remove(mut xs, 1);
    print(a, " ", xs);
    let b: i64 = remove(mut xs, opaque_i64(1, input));
    print(b);
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64, _input: str[1]) -> i64 {
    return x;
}
