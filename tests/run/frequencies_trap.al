fn main(input: str[1]) {
    let c: map[i64, i64; 2] = frequencies([1, 2, 1]);
    print(c);
    let d: map[i64, i64; 2] = frequencies(opaque_array_i64_3([1, 2, 3], input));
    print(d);
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_array_i64_3(x: [i64; 3], _input: str[1]) -> [i64; 3] {
    return x;
}
