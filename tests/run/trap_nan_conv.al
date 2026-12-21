fn main(input: str[1]) { let z: f64 = 0.0; print(i64(opaque_f64(z / z, input))); }

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_f64(x: f64, _input: str[1]) -> f64 {
    return x;
}
