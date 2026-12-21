fn main(input: str[1]) { let a: u64 = 1; let b: u64 = 2; print(a - opaque_u64(b, input)); }

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_u64(x: u64, _input: str[1]) -> u64 {
    return x;
}
