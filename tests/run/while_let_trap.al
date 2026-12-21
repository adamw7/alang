// A while let that keeps matching past its limit traps.
fn main(input: str[1]) {
    var n: i64 = 0;
    while let Option.Some(x) = opaque_option_i64(Option.Some(n), input) limit 3 {
        n = x + 1;
    }
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_option_i64(x: Option<i64>, _input: str[1]) -> Option<i64> {
    return x;
}
