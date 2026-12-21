// expect: W0310
struct Item {
    qty: i64,
}

fn scale(n: i64) -> i64 {
    var x: i64 = 0;
    x = n * 2;
    x = n * 3;
    return x;
}

fn after_last_read(items: [Item; 2]) -> i64 {
    var it: Item = items[0];
    let q: i64 = it.qty;
    it.qty = q + 1;
    return q;
}

fn itself(n: i64) -> i64 {
    var x: i64 = n;
    x = x;
    x += 1;
    return x;
}

fn before_leaving(xs: list[i64; 8]) -> i64 {
    var seen: i64 = 0;
    for x in xs {
        seen += 1;
        if x < 0 {
            seen = 0;
            break;
        }
        if x == 0 {
            seen = 100;
            return x;
        }
    }
    return seen;
}

// Each value here is read: by the next iteration, after a break or a continue, or on one branch only.
fn all_read(xs: list[i64; 8]) -> i64 {
    var prev: i64 = 0;
    var skipped: i64 = 0;
    var last: i64 = -1;
    outer: for x in xs {
        for y in xs {
            if y > x {
                skipped = y;
                continue outer;
            }
            if y == prev {
                last = y;
                break outer;
            }
        }
        if x > prev + skipped {
            print(last);
        }
        prev = x;
    }
    var n: i64 = 0;
    while n < 10 limit 10 {
        n += 1;
    }
    var found: i64 = 0;
    found = for x in xs {
        if x == n {
            n = 1;
            break x;
        }
    } else 0;
    return found + n + last;
}

fn main() {
    print(scale(2), after_last_read([Item(qty: 1), Item(qty: 2)]), itself(1), before_leaving([1]), all_read([1]));
}
