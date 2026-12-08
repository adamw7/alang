// expect: E0221
// A function of an interface needs an impl for its argument's type, and in a generic function a bound naming it.
interface Shown {
    fn show(x: Self) -> str[32];
}

struct P {
    x: i64,
}

fn p_text(p: P) -> str[32] {
    return "p";
}

impl Shown for P {
    show = p_text;
}

fn count_shown<T: Shown>(xs: list[T; _]) -> i64 {
    return len(xs);
}

fn unbounded<T>(x: T) -> str[32] {
    return show(x);
}

fn main() {
    print(count_shown([P(x: 1)]), " ", show(P(x: 2)));
    print(count_shown([1, 2]));
    print(show(true));
    print(unbounded(P(x: 1)));
}
