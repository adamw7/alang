fn main(input: str[1]) {
    var s: str[3] = "ab";
    insert(mut s, 1, 120);
    print(s);
    insert(mut s, opaque_i64(0, input), opaque_u8(121, input));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_u8(x: u8, _input: str[1]) -> u8 {
    return x;
}

fn opaque_i64(x: i64, _input: str[1]) -> i64 {
    return x;
}
