// expect: E0401
fn apply(f: fn(i64) -> i64, x: i64) -> i64 {
    return f(x);
}

fn countdown(n: i64) -> i64 {
    return apply(fn(x: i64) -> i64 => countdown(x - 1), n);
}

fn main() {
    print(countdown(3));
}
