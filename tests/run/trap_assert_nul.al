// The message of an assert is kept whole: the C backend used to cut it at the NUL byte.
fn main(input: str[1]) {
    let ready: bool = false;
    assert opaque_bool(ready, input), "not\0ready \xff";
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_bool(x: bool, _input: str[1]) -> bool {
    return x;
}
