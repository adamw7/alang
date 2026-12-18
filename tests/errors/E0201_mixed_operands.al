// expect: E0201
fn main() {
    let n: i64 = 3;
    let k: i32 = 2;
    let g: f32 = 1.5;
    let f: f64 = 2.0;
    print(n + 0.5);
    print(k < n);
    print(g * f);
}
