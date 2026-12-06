// expect: E0001
fn main() {
    var prices: list[i64; 4] = [1, 2];
    for mut p in prices {
        p += 1;
    }
}
