// expect: E0101
enum Shape {
    Circle(f64),
    Dot,
}

fn main() {
    let d: Shape = Dot;
}
