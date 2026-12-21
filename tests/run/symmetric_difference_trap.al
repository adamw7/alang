// A symmetric difference that does not fit in the capacity of the first set traps.
fn main(input: str[1]) {
    let a: set[i64; 2] = [1, 2];
    let b: set[i64; 4] = [2, 3, 4];
    print(symmetric_difference(b, a));
    print(symmetric_difference(opaque_set_i64_2(a, input), opaque_set_i64_4(b, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_set_i64_4(x: set[i64; 4], _input: str[1]) -> set[i64; 4] {
    return x;
}

fn opaque_set_i64_2(x: set[i64; 2], _input: str[1]) -> set[i64; 2] {
    return x;
}
