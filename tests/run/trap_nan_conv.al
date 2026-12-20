fn main() { let z: f64 = 0.0; print(i64(opaque_f64(z / z))); }

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_f64(x: f64) -> f64 {
    return x;
}
