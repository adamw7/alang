// A u128 that does not fit in an i64 traps on conversion, naming the value.
fn main(input: str[1]) {
    let big: u128 = u128(u64.MAX) + 5;
    print(big);
    print(i64(opaque_u128(big, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_u128(x: u128, _input: str[1]) -> u128 {
    return x;
}
