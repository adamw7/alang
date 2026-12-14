// expect: E0201
fn main() {
    let n: i64 = 3;
    let xs: list[i64; 4] = f"{n}";
    print(xs);
}
