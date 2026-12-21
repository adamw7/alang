fn main(input: str[1]) {
    var rng: u64 = 1;
    let a: i64 = random_int(mut rng, 5, 5);
    print(a);
    let b: i64 = random_int(mut rng, opaque_i64(6, input), opaque_i64(5, input));
    print(b);
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64, _input: str[1]) -> i64 {
    return x;
}
