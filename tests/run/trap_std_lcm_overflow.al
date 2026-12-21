fn main(input: str[1]) {
    print(lcm(u32(65536), u32(65535)));
    print(lcm(opaque_u32(u32(65536), input), opaque_u32(u32(65537), input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_u32(x: u32, _input: str[1]) -> u32 {
    return x;
}
