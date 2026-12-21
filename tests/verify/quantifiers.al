// all(xs, pred): where it holds, every element satisfies pred, which the checks after rely on; over a
// list of known length, a call proves it element by element, or a run shows which element breaks it.

fn small(x: i64) -> bool {
    return x >= 0 and x <= 10;
}

fn safe_div(x: i64) -> bool {
    return 100 / x > 1;
}

fn total(xs: list[i64; 4]) -> i64
    requires all(xs, small)
    ensures result <= 40
{
    var sum: i64 = 0;
    for x in xs {
        sum += x;
    }
    return sum;
}

fn first_ok(xs: list[i64; 4]) -> i64
    requires len(xs) > 1
    requires all(xs, safe_div)
{
    return 100 / xs[1];
}

// A list with one element from a parameter: a run with the counterexample shows which element breaks the
// requires. main passes its input's length, so that `alang check`, which runs a call of known arguments, leaves
// the traps to the run (and to `verify`).
fn total_with(x: i64) -> i64 {
    return total([1, x]);
}

fn first_with(x: i64) -> i64 {
    return first_ok([x, 7]);
}

fn main(input: str[4]) {
    print(total([1, 2, 3]));
    print(total_with(20 + len(input)));
    print(first_ok([5, 7]));
    print(first_with(len(input)));
}
