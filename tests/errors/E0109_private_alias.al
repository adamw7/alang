// expect: E0109
// Under a namespace too: n.helper is as private as helper.
import "lib/private.al" as n;

fn twice(f: fn(i64) -> i64, x: i64) -> i64 {
    return f(f(x));
}

fn main() {
    print(n.shout(1));
    print(n.helper(1), n.EXTRA);
    let b: n.Box = n.Box(n: 1);
    let m: n.Mode = n.Mode.Quiet;
    match m {
        n.Mode.Loud => { print(twice(n.helper, 1), b); }
        _ => { }
    }
}
