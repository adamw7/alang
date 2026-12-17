// expect: E0203
fn main() {
    var xs: list[i64; 8] = [1];
    xs = xs + [2];
    let s: str[8] = "ab";
    print(s * 3);
}
