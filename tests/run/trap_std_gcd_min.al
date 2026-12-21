fn main(input: str[1]) {
    let x: i64 = -9223372036854775807 - 1;
    print(gcd(x, 2));
    print(gcd(opaque_i64(x, input), opaque_i64(0, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64, _input: str[1]) -> i64 {
    return x;
}
