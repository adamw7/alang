// A union that does not fit in the capacity of the first set traps.
fn main(input: str[1]) {
    let a: set[i64; 3] = [1, 2, 3];
    let b: set[i64; 3] = [3, 4];
    print(intersection(a, b));
    print(union(opaque_set_i64_3(a, input), opaque_set_i64_3(b, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_set_i64_3(x: set[i64; 3], _input: str[1]) -> set[i64; 3] {
    return x;
}
