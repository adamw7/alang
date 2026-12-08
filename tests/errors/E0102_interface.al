// expect: E0102
// A bound and an impl name a declared interface.
interface Shown {
    fn show(x: Self) -> str[32];
}

fn b_text(b: bool) -> str[32] {
    return if b then "yes" else "no";
}

impl Shwn for bool {
    show = b_text;
}

fn twice<T: Shwon>(x: T) -> (T, T) {
    return (x, x);
}

fn main() {
    print(twice(1).0);
}
