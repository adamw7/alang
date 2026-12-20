fn main() {
    var rng: u64 = 1;
    let a: i64 = random_int(mut rng, 5, 5);
    print(a);
    let b: i64 = random_int(mut rng, opaque_i64(6), opaque_i64(5));
    print(b);
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64) -> i64 {
    return x;
}
