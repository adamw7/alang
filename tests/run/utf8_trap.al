// A surrogate is not a code point that UTF-8 can encode.
fn main(input: str[1]) {
    var s: str[8] = "x";
    push_char(mut s, opaque_u32(0xD800, input));
    print(s);
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_u32(x: u32, _input: str[1]) -> u32 {
    return x;
}
