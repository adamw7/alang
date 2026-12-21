fn main(input: str[1]) {
    print(percentile([1, 2], 100.0));
    print(percentile(opaque_array_i64_2([1, 2], input), opaque_f64(f64.NAN, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_f64(x: f64, _input: str[1]) -> f64 {
    return x;
}

fn opaque_array_i64_2(x: [i64; 2], _input: str[1]) -> [i64; 2] {
    return x;
}
