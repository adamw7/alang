fn main() {
    var buf: list[u8; 4] = [1];
    push_le(mut buf, u32(7));
    print(buf);
}
