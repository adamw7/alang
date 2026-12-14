// expect: E0201
fn main() {
    let k: i64 = 2;
    let f: fn(i64) -> i64 = fn(x: i64) -> i64 => x * k;
    print(f(1));
}
