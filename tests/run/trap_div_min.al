fn main(input: str[1]) { let a: i32 = -2147483648; let b: i32 = -1; print(a / opaque_i32(b, input)); }

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i32(x: i32, _input: str[1]) -> i32 {
    return x;
}
