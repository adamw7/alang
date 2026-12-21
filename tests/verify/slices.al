// Slices: xs[a..b] and slice(xs, a, b) trap (R0003) unless 0 <= a <= b <= len(xs).

fn window(a: i64, b: i64) -> list[i64; 8]
    requires 0 <= a and a <= b and b <= 8
{
    let xs: [i64; 8] = [1, 2, 3, 4, 5, 6, 7, 8];
    return xs[a..b];
}

/// Fails past the end: n = 9.
fn tail(n: i64) -> list[i64; 8]
    requires n >= 0
{
    let xs: [i64; 8] = [1, 2, 3, 4, 5, 6, 7, 8];
    return xs[n..];
}

fn prefix(s: str[16], n: i64) -> str[16]
    requires n >= 0 and n <= len(s)
{
    return slice(s, 0, n);
}

/// Not proved: s may be empty.
fn middle(s: str[16]) -> str[16] {
    return s[1..len(s) - 1];
}

fn inner(s: str[16]) -> str[16]
    requires len(s) >= 2
{
    return s[1..len(s) - 1];
}

test "slices in bounds" {
    assert len(window(2, 5)) == 3;
    assert len(tail(8)) == 0;
    assert prefix("hello", 2) == "he";
    assert middle("abc") == "b";
    assert inner("abcd") == "bc";
}
