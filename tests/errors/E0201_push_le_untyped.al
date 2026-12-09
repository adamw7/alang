// expect: E0201
fn main() {
    var buf: list[u8; 8] = [];
    push_le(mut buf, 7);
}
