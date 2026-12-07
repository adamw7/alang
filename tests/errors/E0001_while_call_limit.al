// expect: E0001
fn main() {
    var i: i64 = 0;
    let xs: list[i64; 4] = [1, 2];
    while i < len(xs) {
        i += 1;
    }
}
