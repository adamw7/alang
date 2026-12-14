// expect: E0201
fn keep(f: fn(i64) -> i64) -> fn(i64) -> i64 {
    return f;
}

fn main() {
    let k: i64 = 3;
    print(keep(fn(x: i64) -> i64 => x + k)(1));
}
