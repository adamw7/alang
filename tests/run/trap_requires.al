fn half(x: i32) -> i32 requires x % 2 == 0 { return x / 2; }
fn main(input: str[1]) { print(half(4)); print(half(opaque_i32(5, input))); }

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i32(x: i32, _input: str[1]) -> i32 {
    return x;
}
