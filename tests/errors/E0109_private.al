// expect: E0109
// A `priv` declaration is for its own file: another file that imports it cannot name it.
import "lib/private.al";

fn twice(f: fn(i64) -> i64, x: i64) -> i64 {
    return f(f(x));
}

fn main() {
    print(shout(1));
    print(helper(1), EXTRA);
    let b: Box = Box(n: 1);
    let m: Mode = Mode.Quiet;
    let s: Short = "ab";
    print(twice(helper, 1), b, m, s);
}
