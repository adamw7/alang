// Text beyond u128 traps when converted.
fn main(input: str[1]) {
    print(u128("340282366920938463463374607431768211455"));
    print(u128(opaque_str_39("340282366920938463463374607431768211456", input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_str_39(x: str[39], _input: str[1]) -> str[39] {
    return x;
}
