// expect: W0312
struct Point {
    x: i64,
    y: f64,
}

fn unsigned(n: u8, i: i64, xs: list[i64; 4]) -> i64
    requires n >= 0
{
    if n < 0 or n > 255 or 255 >= n {
        return 1;
    }
    if len(xs) >= 0 or len(xs) == -1 or 0 > len(xs) {
        return 2;
    }
    if n <= u8.MAX or i > i64.MAX {
        return 3;
    }
    // These depend on the values.
    if n > 0 or n >= 255 or n == 0 or i >= 0 or len(xs) > 0 {
        return 4;
    }
    return 5;
}

fn itself(p: Point, q: Point, x: f64, ok: bool) -> bool {
    if p.x == p.x or q.x < q.x or (ok and ok) {
        return true;
    }
    if x == x or x != x or x < x or x == f64.NAN or f64.NAN != x {
        return true;
    }
    // A NaN in y makes a Point differ from itself; these also compare different things.
    return p == p or p.x == q.x or (ok and not ok);
}

// What T is changes the answer.
fn positive<T>(xs: list[T; 4], n: T) -> bool {
    return first(xs) == Option.Some(n);
}

fn main() {
    print(unsigned(1, 2, []), itself(Point(x: 1, y: 2.0), Point(x: 1, y: 2.0), 1.0, true), positive([1], 1));
}
