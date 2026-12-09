// N queens: place n queens on an n-by-n board so that none attacks another. The search is the fast
// bitmask one: each row keeps the columns and the two diagonals already taken as bits of a u32, and
// the free squares of a row are one `&` and one `~` away. There is no recursion: the rows form an
// explicit stack, and a `while` with a limit can never run away. Every answer is checked again by a
// slow, obviously correct function, in the `ensures` clause and in the tests.

// The largest board a tool takes: 724 solutions, found among 35,538 squares tried.
const MAX_N: i64 = 10;
// The loop below runs once per square tried plus once per row it backs out of: 70,353 times for
// n = 10, and fewer for every smaller board.
const MAX_ITERATIONS: i64 = 100_000;

// The search state of one row: the squares still to try in it, and the columns and diagonals taken
// by the queens above it.
struct Row {
    free: u32,
    cols: u32,
    left: u32,
    right: u32,
}

const EMPTY_ROW: Row = Row(free: 0, cols: 0, left: 0, right: 0);

fn board_mask(n: i64) -> u32 {
    let one: u32 = 1;
    return (one << u32(n)) - 1;
}

fn lowest_bit(x: u32) -> u32 {
    let one: u32 = 1;
    return one << u32(trailing_zeros(x));
}

// The squares of the next row that no queen so far attacks.
fn child(r: Row, bit: u32, all: u32) -> Row {
    let cols: u32 = r.cols | bit;
    let left: u32 = ((r.left | bit) << 1) & all;
    let right: u32 = (r.right | bit) >> 1;
    return Row(free: all & ~((cols | left) | right), cols: cols, left: left, right: right);
}

// The slow check: no two queens share a column or a diagonal.
fn is_valid(cols: list[i64; MAX_N], n: i64) -> bool {
    if len(cols) != n {
        return false;
    }
    for r1 in 0..n {
        if cols[r1] < 0 or cols[r1] >= n {
            return false;
        }
        for r2 in r1 + 1..n {
            if cols[r1] == cols[r2] or abs(cols[r1] - cols[r2]) == r2 - r1 {
                return false;
            }
        }
    }
    return true;
}

/// How many ways there are to place n queens on an n-by-n board so that none attacks another.
tool fn count_solutions(n: i64) -> i64
    requires n >= 1 and n <= MAX_N
{
    let all: u32 = board_mask(n);
    var rows: [Row; MAX_N] = [EMPTY_ROW; MAX_N];
    rows[0].free = all;
    var row: i64 = 0;
    var found: i64 = 0;
    while row >= 0 limit MAX_ITERATIONS {
        if rows[row].free == 0 {
            row -= 1;
            continue;
        }
        let bit: u32 = lowest_bit(rows[row].free);
        rows[row].free = rows[row].free & ~bit;
        if row == n - 1 {
            found += 1;
        } else {
            rows[row + 1] = child(rows[row], bit, all);
            row += 1;
        }
    }
    return found;
}

/// The first placement in order, as the column of the queen in each row (counted from 0), or null when
/// there is none (n = 2 and n = 3).
tool fn first_solution(n: i64) -> Option<list[i64; MAX_N]>
    requires n >= 1 and n <= MAX_N
    ensures is_none(result) or is_valid(unwrap_or(result, []), n)
{
    let all: u32 = board_mask(n);
    var rows: [Row; MAX_N] = [EMPTY_ROW; MAX_N];
    var placed: list[i64; MAX_N] = [];
    rows[0].free = all;
    var row: i64 = 0;
    while row >= 0 limit MAX_ITERATIONS {
        if rows[row].free == 0 {
            row -= 1;
            if len(placed) > 0 {
                pop(mut placed);
            }
            continue;
        }
        let bit: u32 = lowest_bit(rows[row].free);
        rows[row].free = rows[row].free & ~bit;
        if len(placed) > row {
            placed[row] = i64(trailing_zeros(bit));
        } else {
            push(mut placed, i64(trailing_zeros(bit)));
        }
        if row == n - 1 {
            return Option.Some(placed);
        }
        rows[row + 1] = child(rows[row], bit, all);
        row += 1;
    }
    return Option.None;
}

fn show(cols: list[i64; MAX_N]) {
    for c in cols {
        var line: str[32] = "";
        for i in 0..len(cols) {
            append(mut line, if i == c then "Q " else ". ");
        }
        print(trim_end(line));
    }
}

fn main() {
    for n in 1..=MAX_N {
        print(pad_left(n, 2, ' '), " queens: ", count_solutions(n));
    }
    if let Option.Some(cols) = first_solution(8) {
        print();
        show(cols);
    }
}

test "the known counts" {
    let known: [i64; MAX_N] = [1, 0, 0, 2, 10, 4, 40, 92, 352, 724];
    for i, k in known {
        assert_eq(count_solutions(i + 1), k);
    }
}

test "every first solution is valid, and exists exactly when the count is not zero" {
    for n in 1..=MAX_N {
        let s: Option<list[i64; MAX_N]> = first_solution(n);
        assert is_some(s) == (count_solutions(n) > 0);
    }
    assert first_solution(8) == Option.Some([0, 4, 7, 5, 2, 6, 1, 3]);
}

test "the slow check catches an attack" {
    assert is_valid([1, 3, 0, 2], 4);
    assert not is_valid([0, 2, 4, 1], 4);
    assert not is_valid([0, 1], 4);
}

test "a board too large breaks the contract instead of running long" traps R0006 {
    count_solutions(11);
}
