// expect: E0222
// What an interface declares, and what an impl binds, must fit.
interface Shown {
    fn show(x: Self) -> str[32];
}

interface Bad {
    fn nothing() -> i64;
    fn grow(x: mut Self);
}

struct P {
    x: i64,
}

struct Q {
    y: i64,
}

fn p_text(p: P) -> str[32] {
    return "p";
}

fn q_short(q: Q) -> str[16] {
    return "q";
}

impl Shown for P {
    show = p_text;
}

impl Shown for P {
    show = p_text;
}

impl Shown for Q {
    show = q_short;
}

impl Shown for i64 {
}

impl Shown for bool {
    shw = p_text;
}

struct Box<T: Shown> {
    v: T,
}

fn main() {
    print(show(P(x: 1)));
}
