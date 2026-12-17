// expect: E0102
fn double(x: i64) -> i64 {
    return x * 2;
}

fn main() {
    let xs: list[i64; 4] = [1, 2];
    let ys: list[i64; 4] = xs.map(double);
    let n: i64 = xs.frob();
}
