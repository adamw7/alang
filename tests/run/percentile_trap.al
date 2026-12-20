fn main() {
    print(percentile([1, 2], 100.0));
    print(percentile(opaque_array_i64_2([1, 2]), opaque_f64(f64.NAN)));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_f64(x: f64) -> f64 {
    return x;
}

fn opaque_array_i64_2(x: [i64; 2]) -> [i64; 2] {
    return x;
}
