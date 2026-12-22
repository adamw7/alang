// Code that would trap only with other values, in a branch a known condition rules out, or after a return: none
// of it is an error (E0901), and none of it traps. The checker runs what it knows, loops and calls included.
const DEBUG: bool = false;
const STEP: i64 = 2;

fn half(n: i64) -> i64
    requires n % 2 == 0
{
    return n / 2;
}

/// Traps for an empty list only, which no call here passes.
fn head_of(xs: list[i64; 4]) -> i64 {
    return xs[0];
}

/// What the host says: not known before the run, so nothing that depends on it is.
host fn rate() -> i64;

fn fallback() -> i64 {
    return 3;
}

fn rated() -> i64 {
    return 10 / rate();
}

fn early(n: i64) -> i64 {
    if n > 0 {
        return n;
    }
    return 100 / n;
}

/// The known values make it return before the division, which never runs.
fn stops() -> i64 {
    let k: i64 = 1;
    if k > 0 {
        return 1;
    }
    return 1 / (k - 1);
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

/// Arms a known subject rules out, and loops over nothing, never run: what they would do is no error.
fn ruled_out(n: i64) -> i64 {
    let zero: i64 = 0;
    var r: i64 = 0;
    match zero {
        0 => { r = n; }
        _ => { r = n / zero; }
    }
    let none: Option<i64> = Option.None;
    if let Option.Some(x) = none {
        r += x / zero;
    }
    match n {
        _ if zero == 0 => { r += 1; }
        _ => { r += n / zero; }
    }
    let w: i64 = match zero { 1 => n / zero, _ => n };
    for k in 0..zero {
        r += k / zero;
    }
    let empty: list[i64; 2] = [];
    for x in empty {
        r += x / zero;
    }
    return r + w;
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
    var total: i64 = 0;
    for k in 0..4 {
        total += k;
    }
    // The loop ran before the run: total is 6.
    let share: i64 = 60 / total;
    var found: i64 = -1;
    for k, x in a {
        if x == 2 {
            found = k;
            break;
        }
    }
    let above: i64 = count_if(a, fn(x: i64) -> bool => x > top - 5);
    print(safe, " ", v, " ", q, " ", m, " ", xs, " ", top, " ", a[2], " ", s[1..3], " ", n, " ", 1 << 62, " ",
        half(4), " ", pick(true), " ", pick(false), " ", above, " ", pow(2, 10), " ", share, " ", found, " ",
        head_of([9]), " ", early(5), " ", stops(), " ", ruled_out(5));
}

test "a trap the test means is no error" traps R0002 {
    let z: i64 = 0;
    print(1 / z);
}

test "a host the test binds" with rate = fallback {
    assert rated() == 3;
}

test "one that passes" {
    assert half(8) == 4;
    assert 1 + 1 == 2;
}

// What a statement in a loop sets is not known after the loop, which may not run.
fn set_in_while(n: i64) -> i64 {
    var x: i64 = 1;
    while n > 100 limit 5 {
        for i in 0..3 {
            x = 0;
        }
        if n > 200 {
            break;
        }
    }
    return 10 / x;
}

fn set_in_for(n: i64) -> i64 {
    var x: i64 = 1;
    for k in 0..n {
        for i in 0..3 {
            x = 0;
        }
    }
    return 10 / x;
}

test "a loop that does not run changes nothing" {
    assert set_in_while(len("ab")) == 10;
    assert set_in_for(len("")) == 10;
}

fn below_three(i: i64)
    requires i < 3
{
    print(i);
}

test "a loop that the trap the test means ends" traps R0006 {
    var i: i64 = 0;
    while true limit 10 {
        below_three(i);
        i += 1;
    }
}
