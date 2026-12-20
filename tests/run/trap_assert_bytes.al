// The left and right values of a failed assert keep their bytes too.
fn main() {
    var s: str[4] = "a";
    push(mut s, 200);
    assert opaque_bool(s == "a");
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_bool(x: bool) -> bool {
    return x;
}
