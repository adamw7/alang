fn main() {
    let data: list[u8; 8] = [1, 2, 3];
    let n: u32 = read_le(opaque_list_u8_8(data), opaque_i64(1));
    print(n);
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64) -> i64 {
    return x;
}

fn opaque_list_u8_8(x: list[u8; 8]) -> list[u8; 8] {
    return x;
}
