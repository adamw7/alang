// Keys that are not constants are counted as the literal is built: a third different one does not fit.
fn main(input: str[1]) {
    let x: i64 = opaque_i64(3, input);
    print("before");
    let s: set[i64; 2] = [x, 1, 2];
    print(s);
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64, _input: str[1]) -> i64 {
    return x;
}
