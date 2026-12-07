// expect: E0001
fn main() {
    var xs: list[i64; 4] = [3, 1];
    sort_by(mut xs, |a, b| a < b);
}
