// Only `shout` is for other files.
priv const EXTRA: i64 = 2;

priv fn helper(x: i64) -> i64 {
    return x + EXTRA;
}

fn shout(x: i64) -> i64 {
    return helper(x) * 10;
}

fn largest<T>(xs: list[T; _]) -> T
    requires len(xs) > 0
{
    var best: T = xs[0];
    for x in xs {
        if compare(x, best) > 0 {
            best = x;
        }
    }
    return add_extra(best);
}

priv fn add_extra<T>(x: T) -> T {
    return x;
}
