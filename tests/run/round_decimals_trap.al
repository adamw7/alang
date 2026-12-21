// round(x, decimals) traps on decimals outside 0 to 20.
fn main(input: str[1]) {
    let d: i64 = -1;
    print(round(2.5, 20));
    print(round(opaque_f64(2.5, input), opaque_i64(d, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64, _input: str[1]) -> i64 {
    return x;
}

fn opaque_f64(x: f64, _input: str[1]) -> f64 {
    return x;
}
