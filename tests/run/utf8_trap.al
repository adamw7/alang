// A surrogate is not a code point that UTF-8 can encode.
fn main() {
    var s: str[8] = "x";
    push_char(mut s, opaque_u32(0xD800));
    print(s);
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_u32(x: u32) -> u32 {
    return x;
}
