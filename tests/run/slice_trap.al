// A slice past the end traps, as slice() does.
fn main(input: str[1]) {
    let xs: list[i64; 4] = [1, 2, 3];
    print(xs[1..]);
    print(xs[opaque_i64(2, input)..opaque_i64(5, input)]);
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64, _input: str[1]) -> i64 {
    return x;
}
