// expect: E0202
fn main() {
    let m: Option<list[str[8]; 40]> = re_captures("a", "(a)(b)(c)(d)(e)(f)(g)(h)(i)(j)(k)(l)(m)(n)(o)(p)(q)(r)(s)(t)(u)(v)(w)(x)(y)(z)(a)(b)(c)(d)(e)(f)(g)");
    print(m);
}
