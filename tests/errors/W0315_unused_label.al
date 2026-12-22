// expect: W0315
fn main() {
    outer: for i in 0..3 {
        inner: for j in 0..3 {
            if i == j {
                break outer;
            }
        }
    }
    var n: i64 = 0;
    rows: while n < 5 limit 5 {
        n += 1;
    }
    _kept: for i in 0..n {
        print(i);
    }
}
