fn main(input: str[1]) {
    var x: u8 = 200;
    let zero: u8 = opaque_u8(0, input);
    print(x);
    x %= zero;
    print(x);
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_u8(x: u8, _input: str[1]) -> u8 {
    return x;
}
