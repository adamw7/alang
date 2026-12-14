// expect: E0001
fn main() {
    let xs: list[i64; 4] = [3, 1];
    print(count_if(xs, fn(x) => x > 1));
}
