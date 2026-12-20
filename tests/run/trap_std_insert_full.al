fn main() {
    var s: str[3] = "ab";
    insert(mut s, 1, 120);
    print(s);
    insert(mut s, opaque_i64(0), opaque_u8(121));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_u8(x: u8) -> u8 {
    return x;
}

fn opaque_i64(x: i64) -> i64 {
    return x;
}
