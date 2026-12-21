fn main(input: str[1]) {
    let xs: [i32; 3] = [1, 2, 3];
    let big: u64 = 18446744073709551615;
    print(slice(opaque_array_i32_3(xs, input), opaque_u64(u64(0), input), opaque_u64(big, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_u64(x: u64, _input: str[1]) -> u64 {
    return x;
}

fn opaque_array_i32_3(x: [i32; 3], _input: str[1]) -> [i32; 3] {
    return x;
}
