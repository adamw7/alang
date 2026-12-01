// expect: E0403
// A type that contains itself is reported once, and looking for secrets in it ends.
enum Shape {
    Circle(f64),
    Rect(Shape, f64),
}

struct Node {
    next: Node,
    key: Secret<i64>,
}

fn main() {
    print(Shape.Circle(1.0) == Shape.Circle(1.0));
}
