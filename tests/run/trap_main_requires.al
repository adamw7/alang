// A failed `requires` of main is reported at its name, by the interpreter and by the C backend
// (whose generated C used to call main without the call-site arguments and did not compile).
fn main() requires 1 > opaque_i64(2) {
    print("never printed");
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64) -> i64 {
    return x;
}
