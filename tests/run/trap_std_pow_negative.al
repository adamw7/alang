fn main(input: str[1]) {
    let n: i32 = -2;
    print(pow(opaque_i64(10, input), opaque_i32(n, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i32(x: i32, _input: str[1]) -> i32 {
    return x;
}

fn opaque_i64(x: i64, _input: str[1]) -> i64 {
    return x;
}
