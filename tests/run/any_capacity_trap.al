// A `mut` list of any capacity is still full at its own capacity: push traps there (R0004).
fn fill_up(xs: mut list[i64; _], n: i64) {
    for i in 0..n {
        push(mut xs, i);
    }
}

fn main(input: str[1]) {
    var big: list[i64; 8] = [];
    fill_up(mut big, 5);
    print(big);
    var small: list[i64; 3] = [];
    fill_up(mut small, opaque_i64(5, input));
    print(small);
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64, _input: str[1]) -> i64 {
    return x;
}
