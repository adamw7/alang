fn main() { var i: i32 = 0; while opaque_bool(true) limit 3 { i += 1; print(i); } }

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_bool(x: bool) -> bool {
    return x;
}
