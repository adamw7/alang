// expect: E0201
fn main() {
    var buf: list[u8; 8] = [];
    push_be(mut buf, -2);
}
