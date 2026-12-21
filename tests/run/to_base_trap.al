// A base outside 2 to 36 traps.
fn main(input: str[1]) {
    print(to_base(10, 16));
    let base: i64 = 37;
    print(to_base(opaque_i64(10, input), opaque_i64(base, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64, _input: str[1]) -> i64 {
    return x;
}
