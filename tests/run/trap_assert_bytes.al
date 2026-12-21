// The left and right values of a failed assert keep their bytes too.
fn main(input: str[1]) {
    var s: str[4] = "a";
    push(mut s, 200);
    assert opaque_bool(s == "a", input);
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_bool(x: bool, _input: str[1]) -> bool {
    return x;
}
