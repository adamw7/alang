// What the file offers others is `shout`; the rest is its own.
priv const EXTRA: i64 = 2;

priv struct Box {
    n: i64,
}

priv enum Mode {
    Loud,
    Quiet,
}

priv type Short = str[4];

priv fn helper(x: i64) -> i64 {
    return x + EXTRA;
}

fn shout(x: i64) -> i64 {
    let b: Box = Box(n: x);
    let m: Mode = Mode.Loud;
    let s: Short = "ab";
    if m == Mode.Quiet or len(s) == 0 {
        return 0;
    }
    return helper(b.n);
}
