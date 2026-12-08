// expect: E0210
// Only a set of an enum whose variants carry no values may leave out its capacity.
enum Shape { Dot, Circle(f64) }
fn main() {
    var a: set[i64] = [];
    var b: set[Shape] = [];
    print(a, b);
}
