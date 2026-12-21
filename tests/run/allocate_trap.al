fn main(input: str[1]) {
    print(allocate(10, [1, 2]));
    print(allocate(opaque_i64(10, input), opaque_array_i64_4([3, -1, i64.MAX, i64.MAX], input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_array_i64_4(x: [i64; 4], _input: str[1]) -> [i64; 4] {
    return x;
}

fn opaque_i64(x: i64, _input: str[1]) -> i64 {
    return x;
}
