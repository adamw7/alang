fn main() {
    var s: str[4] = "ab";
    let c: u8 = remove(mut s, opaque_i64(-1));
    print(c);
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64) -> i64 {
    return x;
}
