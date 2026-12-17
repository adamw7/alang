// expect: E0201
fn main() {
    let xs: list[i64; 4] = [5, 7];
    for (i, x) in xs {
        print(i, x);
    }
}
