// Stored in a str, the text must fit its capacity (R0004).
fn main(input: str[1]) {
    let ok: str[4] = pad_left(12, 4, '0');
    print(ok);
    let n: i64 = 12345;
    let short: str[4] = pad_left(opaque_i64(n, input), opaque_i64(2, input), opaque_u8(' ', input));
    print(short);
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_u8(x: u8, _input: str[1]) -> u8 {
    return x;
}

fn opaque_i64(x: i64, _input: str[1]) -> i64 {
    return x;
}
