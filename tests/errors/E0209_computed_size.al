// expect: E0209
// A constant computed by functions has its value only once the types are checked, so it cannot size one.
const SIZE: i64 = half(8);

fn half(x: i64) -> i64 {
    return x / 2;
}

fn head_of(xs: [i64; SIZE]) -> i64 {
    return xs[0];
}

fn main() {
    print(head_of([1, 2, 3, 4]));
}
