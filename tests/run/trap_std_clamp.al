fn main(input: str[1]) {
    print(clamp(1.5, 0.0, 1.0));
    let lo: f64 = 0.0 / 0.0;
    print(clamp(opaque_f64(0.5, input), opaque_f64(lo, input), opaque_f64(1.0, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_f64(x: f64, _input: str[1]) -> f64 {
    return x;
}
