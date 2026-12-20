// Code that would trap only with other values, or in a branch a known condition rules out: none of it is an
// error (E0901), and none of it traps.
const DEBUG: bool = false;
const STEP: i64 = 2;

fn half(n: i64) -> i64
    requires n % 2 == 0
{
    return n / 2;
}

fn pick(flag: bool) -> i64 {
    var d: i64 = 0;
    if flag {
        d = 4;
    }
    // d may be 0 or 4 here: dividing by it is not known to trap.
    if d != 0 {
        return 100 / d;
    }
    return 0;
}

fn main() {
    let zero: i64 = 0;
    if DEBUG {
        print(1 / zero);
    }
    let safe: bool = false and 1 / zero == 0;
    let v: i64 = if true then 7 else 1 / zero;
    var i: i64 = 0;
    while i < 3 limit 5 {
        i += 1;
    }
    let q: i64 = 12 / i;
    var m: map[str[4], i64; 2] = [];
    m["a"] = 1;
    m["a"] += 1;
    var xs: list[i64; 3] = [];
    push(mut xs, 5);
    push(mut xs, 6);
    let top: i64 = pop(mut xs);
    let a: [i64; 3] = [1, 2, 3];
    let s: str[8] = "abcdef";
    var n: i64 = 0;
    while true limit 10 {
        n += STEP;
        if n > 6 {
            break;
        }
    }
    for k in 0..6 step STEP {
        n += k;
    }
    let big: [u8; 1048576] = [0; 1048576];
    let above: i64 = count_if(a, fn(x: i64) -> bool => x > top - 5);
    print(safe, " ", v, " ", q, " ", m, " ", xs, " ", top, " ", a[2], " ", s[1..3], " ", n, " ", 1 << 62, " ",
        half(4), " ", pick(true), " ", pick(false), " ", big[1048575], " ", above, " ", pow(2, 10));
}

test "a trap the test means is no error" traps R0002 {
    let z: i64 = 0;
    print(1 / z);
}

test "one that passes" {
    assert half(8) == 4;
    assert 1 + 1 == 2;
}
