// A call meets the callee's `requires`, and may count on its `ensures` afterwards; `ensures` holds on every return.

fn clamp_percent(x: i64) -> i64
    ensures result >= 0 and result <= 100
{
    if x < 0 {
        return 0;
    }
    if x > 100 {
        return 100;
    }
    return x;
}

fn scale(p: i64) -> i64
    requires p >= 0 and p <= 100
{
    return p * 1000;
}

fn scaled(x: i64) -> i64 {
    // clamp_percent's ensures is all scale's requires needs.
    return scale(clamp_percent(x));
}

fn scaled_badly(x: i64) -> i64 {
    return scale(x);
}

fn sign_of(x: i64) -> i64
    ensures result == -1 or result == 0 or result == 1
    ensures result * x >= 0
{
    if x < 0 {
        return -1;
    }
    return if x == 0 then 0 else 1;
}

fn wrong_max(a: i64, b: i64) -> i64
    ensures result >= a and result >= b
{
    if a > b {
        return a;
    }
    return a;
}

fn checked(n: i64) -> i64 {
    assert n * 0 == 0;
    assert n != 7, "n is not 7";
    return n;
}

// The input decides an argument, so that `alang check`, which runs a call of known arguments, leaves the trap to
// the run (and to `verify`).
fn main(input: str[4]) {
    print(scaled(150), scaled_badly(5), sign_of(-4), wrong_max(1, 2 + len(input)), checked(3));
}
