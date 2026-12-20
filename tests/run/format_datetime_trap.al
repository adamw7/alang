fn main() {
    print(format_datetime(253402300799));
    print(format_datetime(opaque_i64(253402300800)));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64) -> i64 {
    return x;
}
