fn main(input: str[1]) {
    let zero: list[i64; 3] = allocate(10, [0, 0, 1]);
    print(zero);
    print(allocate(opaque_i64(10, input), opaque_array_i64_2([i64.MAX, 1], input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_array_i64_2(x: [i64; 2], _input: str[1]) -> [i64; 2] {
    return x;
}

fn opaque_i64(x: i64, _input: str[1]) -> i64 {
    return x;
}
