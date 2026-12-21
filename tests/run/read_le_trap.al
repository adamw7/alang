fn main(input: str[1]) {
    let data: list[u8; 8] = [1, 2, 3];
    let n: u32 = read_le(opaque_list_u8_8(data, input), opaque_i64(1, input));
    print(n);
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64, _input: str[1]) -> i64 {
    return x;
}

fn opaque_list_u8_8(x: list[u8; 8], _input: str[1]) -> list[u8; 8] {
    return x;
}
