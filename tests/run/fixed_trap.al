// fixed() takes 0 to 20 decimals (R0013); the trap comes before anything of the print is written.
fn main(input: str[1]) {
    var d: u64 = 20;
    print(fixed(1.0, d));
    d += 1;
    print("never: ", fixed(opaque_f64(1.0, input), opaque_u64(d, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_u64(x: u64, _input: str[1]) -> u64 {
    return x;
}

fn opaque_f64(x: f64, _input: str[1]) -> f64 {
    return x;
}
