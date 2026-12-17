// expect: E0102
enum Shape {
    Circle(f64),
    Dot,
}

fn main() {
    let a: Option<i64> = Some(3);
    let b: Result<i64, str[8]> = Err("no");
    let c: Shape = Circle(1.0);
}
