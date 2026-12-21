fn main(input: str[1]) {
    let x: u16 = 7;
    print(clamp(opaque_u16(x, input), opaque_u16(10, input), opaque_u16(2, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_u16(x: u16, _input: str[1]) -> u16 {
    return x;
}
