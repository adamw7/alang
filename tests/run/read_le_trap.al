fn main() {
    let data: list[u8; 8] = [1, 2, 3];
    let n: u32 = read_le(data, 1);
    print(n);
}
