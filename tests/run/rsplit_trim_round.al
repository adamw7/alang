// rsplit_once, trim(s, chars) and its start and end forms, and round(x, decimals).
fn main() {
    // rsplit_once: at the last separator.
    print(rsplit_once("a.tar.gz", '.'), " ", rsplit_once("abc", "=="), " ", rsplit_once("a===b", "=="), " ", rsplit_once("", ','));
    print(rsplit_once("==", "=="), " ", rsplit_once("k=v", '='), " ", split_once("a.b.c", '.'), " ", rsplit_once("a.b.c", '.'));
    let addr: str[32] = "user@mail@example.com";
    if let Option.Some((user, host)) = rsplit_once(addr, '@') {
        print(user, " at ", host, " ", cap(host));
    }
    let wide: Option<(str[8], str[40])> = rsplit_once("x:y", ':');
    if let Option.Some((a, b)) = wide {
        print(a, " ", b, " ", cap(a), " ", cap(b));
    }
    // trim(s, chars): any of the characters, at either end, whole UTF-8 characters.
    print(trim("//a/b//", '/'), "|", trim_start("007", '0'), "|", trim_end("2.500", '0'), "|", trim("\"hi'", "\"'"), "|");
    print(trim("abc", ""), "|", trim("--", '-'), "|", trim("", "x"), "|", trim_end("a.b..", "."), "|", trim_start(" \t x ", " \t"), "|");
    print(trim("ééaéè", "é"), "|", trim_end("xèé", "é"), "|", trim("€a€", "€"), "|", trim_start("éx", "è"), "|");
    var s: str[16] = "xx/a/xx";
    s = trim(s, "x/");
    print(s, " ", len(s), " ", cap(s));
    let sep: u8 = '/';
    let path: str[24] = "/usr/local/";
    print(trim_start(path, sep), "|", trim_end(path, sep), "|", trim(path, sep));
    // round(x, decimals): halves away from zero, on the exact value of x.
    print(round(2.345678, 2), " ", round(0.125, 2), " ", round(-0.125, 2), " ", round(-0.001, 2), " ", round(2.5, 0), " ", round(-2.5, 0));
    let third: f64 = 1.0 / 3.0;
    print(round(third, 4), " ", to_json(round(third, 20)), " ", round(-1.005, 2), " ", round(0.285, 2), " ", to_json(round(1e300, 3)), " ", round(4503599627370497.0, 2));
    let n: u8 = 3;
    let small: f32 = 2.675;
    print(round(3.14159, n), " ", round(small, 2), " ", round(f32(1.0) / 3.0, 3), " ", round(123.456, i32(0)));
    print(round(0.0, 2), " ", round(-0.0, 2), " ", is_nan(round(sqrt(-1.0), 2)), " ", round(1.0 / 0.0, 2), " ", round(-1.0 / 0.0, 2));
    print(to_json(round(19.999, 2)), " ", to_json(round(1234.5678, 1)), " ", to_json(round(-0.0000001, 6)));
}
