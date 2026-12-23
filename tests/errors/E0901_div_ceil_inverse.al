// expect: E0901
fn f(a: i64) -> i64 {
    return div_ceil(a, 0) + div_round(a, 0);
}

fn g(a: i64) -> Option<i64> {
    return mod_inverse(a, 0);
}

fn main() {
    print(f(2), g(3));
}
