// expect: E0201 E0203
// round(x, decimals), trim(s, chars) and rsplit_once check their arguments.
fn main() {
    let n: i64 = 1234;
    let s: str[8] = "/a/";
    print(round(n, 2), round(2.5, 1.5), trim(s, 1.5), trim_end(n, '/'), rsplit_once(n, ','));
}
