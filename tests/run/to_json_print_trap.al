// The JSON of an infinity traps where to_json is called, before print writes anything and before the
// arguments after it are evaluated, on both backends.
fn main() {
    let big: f64 = 1e300;
    print("before ", to_json(opaque_array_f64_2([1.0, big * big])), " ", str[4](opaque_i64(123456789)));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64) -> i64 {
    return x;
}

fn opaque_array_f64_2(x: [f64; 2]) -> [f64; 2] {
    return x;
}
