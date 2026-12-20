// The message of an assert is kept whole: the C backend used to cut it at the NUL byte.
fn main() {
    let ready: bool = false;
    assert opaque_bool(ready), "not\0ready \xff";
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_bool(x: bool) -> bool {
    return x;
}
