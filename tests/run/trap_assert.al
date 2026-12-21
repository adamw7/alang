fn main(input: str[1]) { let x: i32 = 2; assert opaque_bool(x * 2 == 5, input), "math"; }

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_bool(x: bool, _input: str[1]) -> bool {
    return x;
}
