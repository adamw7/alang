// expect: E0901
// An operation on values known before the run traps on every run that reaches it: literals, constants and the
// variables set from them, which the checker evaluates as a run would.
const LIMIT: u8 = 200;

fn known() -> i64 {
    let a: [i64; 3] = [1, 2, 3];
    let i: i64 = 3;
    let total: u8 = LIMIT + 100;
    let zero: i64 = 0;
    let q: i64 = 10 / zero;
    let x: i64 = a[i];
    let b: u8 = u8(LIMIT + 0) * 2;
    let n: i64 = i64("12a");
    let s: str[2] = str[2](12345);
    let p: i64 = pow(2, -1);
    let d: i64 = days_in_month(2026, 13);
    let r: u32 = 1 << 32;
    assert len(a) == 4;
    return q + x + i64(total) + i64(b) + n + p + d + i64(r) + len(s);
}

fn never() -> i64
    requires 1 > 2
    ensures 1 + 1 == 3
{
    return 0;
}

fn main() {
    print(known(), never());
}
