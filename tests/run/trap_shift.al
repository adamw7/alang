fn main(input: str[1]) { let n: u32 = 32; print(u32(1) << opaque_u32(n, input)); }

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_u32(x: u32, _input: str[1]) -> u32 {
    return x;
}
