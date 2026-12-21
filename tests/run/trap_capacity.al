fn main(input: str[1]) { var xs: list[u8; 2] = [1, 2]; push(mut xs, opaque_u8(3, input)); print(xs); }

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_u8(x: u8, _input: str[1]) -> u8 {
    return x;
}
