// expect: E0901
// A test written `traps CODE` means that trap, which is not an error; a trap of another code still is.
fn half(n: i64) -> i64
    requires n % 2 == 0
{
    return n / 2;
}

test "odd is refused" traps R0006 {
    half(3);
}

test "divides by zero on purpose" traps R0002 {
    let zero: i64 = 0;
    print(1 / zero);
}

test "expects one trap, meets another" traps R0006 {
    var xs: list[i64; 1] = [1];
    push(mut xs, 2);
}

test "always fails" {
    assert half(4) == 3 or false;
    assert 1 + 1 == 3;
}
