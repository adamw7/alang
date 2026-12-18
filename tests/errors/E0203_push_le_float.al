// expect: E0203
fn main() {
    var buf: list[u8; 8] = [];
    push_le(mut buf, 1.5);
}
