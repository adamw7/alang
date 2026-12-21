// Loop invariants hold before the first iteration: a guess such as `found >= 0`, false for a variable that starts at
// -1, is never assumed, since together with `found <= -1` it would contradict, and every check after it would pass.

/// The last index of x in xs, or -1: never below -1, but not always below 0.
fn last_index(xs: list[i64; 16], x: i64) -> i64
    ensures result >= -1 and result < 16
{
    var found: i64 = -1;
    for i, v in xs {
        if v == x {
            found = i;
        }
    }
    return found;
}

fn set_in_loop(n: i64) -> i64
    requires n >= 0 and n <= 10
{
    var found: i64 = -1;
    for _ in 0..n {
        found = 5;
    }
    assert found < 0;
    return found;
}

fn counted(n: i64) -> i64
    requires n >= 0 and n <= 10
{
    var lo: i64 = 3;
    var hi: i64 = 0;
    var k: i64 = 0;
    while k < n limit 10 {
        lo += 1;
        hi += 1;
        k += 1;
    }
    assert lo <= hi;
    return lo;
}

// The input decides an argument, so that `alang check`, which runs a call of known arguments, leaves the trap to
// the run (and to `verify`).
fn main(input: str[4]) {
    print(last_index([1, 2, 1], 1), set_in_loop(0), counted(3 + len(input)));
}
