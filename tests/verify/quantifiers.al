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

fn main() {
    print(total([1, 2, 3]));
    print(total([1, 20]));
    print(first_ok([5, 7]));
    print(first_ok([0, 7]));
}
