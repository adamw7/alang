// Queues: pop_front traps (R0012) on an empty list, str or deque; push_front (R0004) on a full deque.

fn first_of(xs: list[i64; 8]) -> i64
    requires len(xs) > 0
{
    var ys: list[i64; 8] = xs;
    return pop_front(mut ys);
}

/// Not proved: xs may be empty.
fn take_first(xs: list[i64; 8]) -> i64 {
    var ys: list[i64; 8] = xs;
    return pop_front(mut ys);
}

fn both_ends(n: i64) -> i64
    requires n >= 0 and n <= 1000
{
    var q: deque[i64; 4] = [];
    push_front(mut q, n);
    push(mut q, n + 1);
    let front: i64 = pop_front(mut q);
    let back: i64 = pop(mut q);
    if front != n or back != n + 1 {
        return -1;
    }
    return len(q);
}

/// Fails: the fifth push_front finds the deque full.
fn overfill(n: i64) -> i64 {
    var q: deque[i64; 4] = [];
    for i in 0..5 {
        push_front(mut q, n);
    }
    return len(q);
}

test "queues" {
    assert first_of([4, 5]) == 4;
    assert take_first([6]) == 6;
    assert both_ends(3) == 0;
}

test "a full deque" traps R0004 {
    print(overfill(1));
}
