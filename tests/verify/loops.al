// Loops: the verifier infers invariants (bounds that every iteration keeps) and proves what follows from them.

/// The index of target in the sorted array, or -1.
fn search(xs: [i32; 10], target: i32) -> i64
    ensures result >= -1 and result < 10
{
    var lo: i64 = 0;
    var hi: i64 = len(xs);
    while lo < hi limit 64 {
        let mid: i64 = lo + (hi - lo) / 2;
        if xs[mid] == target {
            return mid;
        } else if xs[mid] < target {
            lo = mid + 1;
        } else {
            hi = mid;
        }
    }
    return -1;
}

fn sum_below(n: i64) -> i64
    requires n >= 0 and n <= 1000000
    ensures result >= 0
{
    var total: i64 = 0;
    for i in 0..n {
        total += i;
    }
    return total;
}

fn squares(n: i64) -> list[i64; 32]
    requires n >= 0 and n <= 32
    ensures len(result) == n
{
    var out: list[i64; 32] = [];
    for i in 0..n {
        push(mut out, i * i);
    }
    return out;
}

fn too_many(n: i64) -> list[i64; 8]
    requires n >= 0 and n <= 10
{
    var out: list[i64; 8] = [];
    for i in 0..n {
        push(mut out, i);
    }
    return out;
}

fn count_digits(s: str[64]) -> i64
    ensures result >= 0 and result <= 64
{
    var n: i64 = 0;
    for c in s {
        if is_digit(c) {
            n += 1;
        }
    }
    return n;
}

fn digit_sum(s: str[64]) -> i64
    ensures result >= 0
{
    var total: i64 = 0;
    for c in s {
        if is_digit(c) {
            total += i64(c - '0');
        }
    }
    return total;
}

fn last_index(xs: list[i64; 16], x: i64) -> i64
    ensures result >= -1 and result < 16
{
    var found: i64 = -1;
    for i, v in xs {
        if v == x {
            found = i;
        }
    }
    return found;
}

fn main() {
    let xs: [i32; 10] = [1, 3, 5, 7, 9, 11, 13, 15, 17, 19];
    print(search(xs, 7), sum_below(10), len(squares(4)), len(too_many(3)), count_digits("a1b2"), digit_sum("19"));
    print(last_index([1, 2, 1], 1));
}
