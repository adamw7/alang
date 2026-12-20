fn main() {
    let x: i64 = -9223372036854775807 - 1;
    print(gcd(x, 2));
    print(gcd(opaque_i64(x), opaque_i64(0)));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64) -> i64 {
    return x;
}
