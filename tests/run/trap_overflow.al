fn main(input: str[1]) { let x: i32 = 2147483647; print("before"); let y: i32 = x + opaque_i32(1, input); print(y); }

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i32(x: i32, _input: str[1]) -> i32 {
    return x;
}
