// An assignment is checked in the order it runs: its value first, then the place it is stored in. In
// xs[i] = xs[i] + 1 the read on the right traps for a bad i, so that is the check that fails, and the index on
// the left, reached only once the right is in bounds, is proved.

fn bump(i: i64) -> i64 {
    var xs: [i64; 4] = [0; 4];
    xs[i] = xs[i] + 1;
    return xs[0];
}

fn bump_in_place(i: i64) -> i64 {
    var xs: [i64; 4] = [0; 4];
    xs[i] += 1;
    return xs[0];
}

fn main() {
    print(bump(1), bump_in_place(2));
}
