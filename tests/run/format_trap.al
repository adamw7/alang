// Stored in a str, the text must fit its capacity (R0004).
fn main() {
    let ok: str[4] = pad_left(12, 4, '0');
    print(ok);
    let n: i64 = 12345;
    let short: str[4] = pad_left(opaque_i64(n), opaque_i64(2), opaque_u8(' '));
    print(short);
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_u8(x: u8) -> u8 {
    return x;
}

fn opaque_i64(x: i64) -> i64 {
    return x;
}
