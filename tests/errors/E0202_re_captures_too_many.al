// expect: E0202
fn main() {
    let m: Option<list[str[8]; 16]> = re_captures("a", "(a)(b)(c)(d)(e)(f)(g)(h)(i)(j)");
    print(m);
}
