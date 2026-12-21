// swap evaluates both positions before it checks either: the division traps first, on both backends.
fn main(input: str[1]) {
    var xs: list[i64; 4] = [1, 2];
    let zero: i64 = 0;
    swap(mut xs, 5, 1 / opaque_i64(zero, input));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64, _input: str[1]) -> i64 {
    return x;
}
