// A step that is not positive traps when the loop starts.
fn total(step: i64) -> i64 {
    var n: i64 = 0;
    for i in 0..10 step step {
        n += i;
    }
    return n;
}

fn main(input: str[1]) {
    print(total(3));
    print(total(opaque_i64(0, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64, _input: str[1]) -> i64 {
    return x;
}
