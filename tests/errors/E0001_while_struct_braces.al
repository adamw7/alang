// expect: E0001
struct Point {
    x: i64,
}

fn main() {
    var p: Point = Point(x: 1);
    while p != Point { x: 0 } limit 10 {
        p = Point(x: 0);
    }
}
