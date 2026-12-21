// A shift by 128 or more is out of range for an i128.
fn main(input: str[1]) {
    let one: i128 = 1;
    print(one << 127);
    let n: i128 = i128(200) * i128(u64.MAX);
    print(one << opaque_i128(n, input));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i128(x: i128, _input: str[1]) -> i128 {
    return x;
}
