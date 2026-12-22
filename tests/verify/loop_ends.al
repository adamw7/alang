// What holds where a loop ends, and which element `rev` is at: each check below that is not proved traps
// in a test, or for a small argument.

// The condition is evaluated once more after the last iteration the limit allows: xs[4] when no element is 0.
fn first_zero(xs: [i64; 4]) -> i64 {
    var i: i64 = 0;
    while xs[i] != 0 limit 4 {
        i += 1;
    }
    return i;
}

fn first_zero_checked(xs: [i64; 4]) -> i64 {
    var i: i64 = 0;
    while i < 4 and xs[i] != 0 limit 4 {
        i += 1;
    }
    return i;
}

// A loop that never runs says nothing about its limit.
fn limit_below_zero(n: i64) -> i64 {
    var i: i64 = 0;
    while i > 5 limit n {
        i += 1;
    }
    assert n >= 0;
    return n;
}

fn advance(n: mut i64, go: bool) -> Option<i64>
    ensures not is_some(result) or n == 0
    ensures is_some(result) or n == 100
{
    if go {
        n = 0;
        return Option.Some(1);
    }
    n = 100;
    return Option.None;
}

// The call that ends a `while let` changes n too.
fn last_call(go: bool) -> i64 {
    var n: i64 = 0;
    var c: i64 = 0;
    while let Option.Some(_) = advance(mut n, go and c < 3) limit 10 {
        c = min(c, 9) + 1;
    }
    assert n <= 0;
    return n;
}

fn last_call_or_break(go: bool) -> i64 {
    var n: i64 = 0;
    var c: i64 = 0;
    while let Option.Some(x) = advance(mut n, go and c < 3) limit 10 {
        if x > 5 {
            break;
        }
        c = min(c, 9) + 1;
    }
    assert n <= 0;
    return n;
}

// With `rev` the index goes down from the last.
fn rev_counts_up(xs: [i64; 3]) {
    var k: i64 = 0;
    for i, x in rev xs {
        assert i == k;
        k = min(k, 9) + 1;
    }
}

fn rev_starts_at_the_last(xs: [i64; 3]) {
    var k: i64 = 0;
    for i, x in rev xs {
        assert i == 2 - k;
        k += 1;
    }
}

test "the condition is evaluated past the limit" traps R0003 {
    print(first_zero([1, 1, 1, 1]));
}

test "checked first, it is not" {
    assert first_zero_checked([1, 1, 1, 1]) == 4;
}

test "a limit below 0 is no trap by itself" traps R0005 {
    print(limit_below_zero(-1));
}

test "the last call changes n" traps R0005 {
    print(last_call(true));
}

test "the last call changes n, with a break" traps R0005 {
    print(last_call_or_break(true));
}

test "rev starts at the last index" traps R0005 {
    rev_counts_up([1, 2, 3]);
}

test "rev goes down" {
    rev_starts_at_the_last([1, 2, 3]);
}
