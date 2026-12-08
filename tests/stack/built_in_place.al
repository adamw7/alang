// A let/var's value made anew, or widened, is built in the variable itself, and a part of a struct, tuple,
// list or variant literal in its place in the value being made: none of them is first made in a temporary
// of its own and then copied. The bound counts each value once, so each of these 400 KB values must
// really be on the stack only once.
struct Page {
    text: str[400000],
    n: i64,
}

enum Slot {
    Full(Page),
    Empty,
}

fn page(n: i64) -> Page {
    return Page(text: "page", n: n);
}

fn pick(n: i64) -> i64 {
    return n % 3;
}

fn main() {
    let k: i64 = pick(4);
    var empty: list[[i64; 50000]; 1] = [];
    let filled: [i64; 50000] = [k; 50000];
    let wide: str[400000] = "wide";
    let made: Page = page(2);
    let lit: Page = Page(text: "lit", n: 3);
    let nested: (Page, i64) = (Page(text: "nested", n: 4), 5);
    let some: Slot = Slot.Full(page(6));
    let none: Slot = Slot.Empty;
    let chosen: Page = if k > 0 then Page(text: "then", n: 7) else page(8);
    let matched: Page = match k {
        1 => page(9),
        _ => Page(text: "other", n: 10),
    };
    let pages: list[Page; 1] = [page(11)];
    push(mut empty, filled);
    print(len(empty), " ", filled[0], " ", wide, " ", made.text, " ", lit.n, " ", nested.0.text, " ", nested.1);
    if let Slot.Full(p) = some {
        print(p.n);
    }
    print(none == Slot.Empty, " ", chosen.text, " ", matched.n, " ", pages[0].n);
}
