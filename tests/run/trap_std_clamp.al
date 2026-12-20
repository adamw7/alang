fn main() {
    print(clamp(1.5, 0.0, 1.0));
    let lo: f64 = 0.0 / 0.0;
    print(clamp(opaque_f64(0.5), opaque_f64(lo), opaque_f64(1.0)));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_f64(x: f64) -> f64 {
    return x;
}
