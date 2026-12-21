fn main(input: str[1]) { var i: i32 = 0; while opaque_bool(true, input) limit 3 { i += 1; print(i); } }

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_bool(x: bool, _input: str[1]) -> bool {
    return x;
}
