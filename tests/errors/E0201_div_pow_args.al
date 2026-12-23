// expect: E0102 E0201 E0203
fn main() {
    print(div_ceil(7.0, 2.0));
    print(checked_div(1, 2.0));
    print(checked_pow(2.0, 3.0));
    print(checked_pow(2, 0.5));
    print(mod_inverse(i32(3), i64(7)));
    print(ceil_div(7, 2));
    print(modinv(3, 7));
    print(html_decode("&lt;"));
    print(safe_pow(2, 3));
}
