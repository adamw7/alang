// expect: E0201
fn main() {
    let data: list[u8; 8] = [1, 2, 3, 4];
    print(read_le(data, 0));
}
