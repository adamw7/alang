// `test "..." prints "..."`: the test passes only if its body prints exactly that text.
fn report(xs: list[i64; 8]) {
    for x in xs {
        print(x, " squared is ", x * x);
    }
}

fn main() {
    report([1, 2]);
}

test "one line" prints "3 squared is 9\n" {
    report([3]);
}

test "several lines" prints """
    1 squared is 1
    2 squared is 4
    """ {
    report([1, 2]);
}

test "nothing" prints "" {
    report([]);
}
