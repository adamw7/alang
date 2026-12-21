// expect: W0314
fn holds(xs: list[i64; 4], want: i64) -> bool {
    for x in xs {
        if x == want {
            return true;
        } else {
            return false;
        }
    }
    return false;
}

fn once(n: i64) -> i64 {
    var k: i64 = n;
    while k > 0 limit 10 {
        k -= 1;
        break;
    }
    outer: for i in 0..n {
        for j in 0..n {
            if j == k {
                continue outer;
            }
            k += i;
        }
        return k;
    }
    for i in 0..n {
        for j in 0..n {
            if i == j {
                continue;
            }
        }
        match i {
            0 => { return 1; }
            _ => { break; }
        }
    }
    return k;
}

// A map, a set and pieces of text have no first(xs): a loop that takes one element is how to do it.
fn any_key(m: map[i64, i64; 4], line: str[16]) -> i64 {
    for k in m {
        return k;
    }
    for w in words(line) {
        return len(w);
    }
    return 0;
}

fn main() {
    print(holds([1], 1), once(2), any_key([(1, 2)], "a b"));
}
