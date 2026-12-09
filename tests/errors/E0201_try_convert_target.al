// expect: E0201
fn main() {
    let x: Option<f64> = try_convert(3);
    print(x);
}
