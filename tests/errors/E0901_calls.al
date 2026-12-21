// expect: E0901
// A call of the program's functions with known arguments runs before the run: a trap inside it is reported at the
// call, with where it is. Whole loops, branches and calls that change their `mut` arguments run too.
fn front(xs: list[i64; 4]) -> i64 {
    return xs[0];
}

fn midpoint(lo: i32, hi: i32) -> i32 {
    return (lo + hi) / 2;
}

fn bigger(x: i64) -> i64
    ensures result > x
{
    return x;
}

fn fill_up(xs: mut list[i64; 3], n: i64) {
    for i in 0..n {
        push(mut xs, i);
    }
}

fn main() {
    let none: list[i64; 4] = [];
    print(front(none));
    print(midpoint(2_000_000_000, 2_100_000_000));
    print(bigger(1));
    var small: list[i64; 3] = [];
    fill_up(mut small, 5);
    var stock: map[str[8], i64; 4] = [("apple", 3)];
    for k, v in stock {
        stock[k] = v + 1;
    }
    print(stock["kiwi"]);
    var t: u8 = 0;
    for i in 0..30 {
        t += 10;
    }
    let odd: i64 = count_if([1, 0, 2], fn(x: i64) -> bool => 10 / x > 1);
    print(t, odd);
}
