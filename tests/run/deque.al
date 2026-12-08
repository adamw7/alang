// deque[T; N]: a ring of up to N values, added and taken at either end without moving the others.
const START: deque[i64; 4] = [1, 2];
const GRID: [str[5]; 4] = ["S..#.", ".#...", "...#.", "#...G"];

struct Window {
    last: deque[i64; 3],
    total: i64,
}

/// Adds x to the window of the last three values, dropping the oldest when it is full.
fn slide(w: mut Window, x: i64) {
    if len(w.last) == cap(w.last) {
        let old: i64 = pop_front(mut w.last);
        w.total -= old;
    }
    push(mut w.last, x);
    w.total += x;
}

fn sum_all<T>(q: deque[T; _], f: fn(T) -> i64) -> i64 {
    var t: i64 = 0;
    for x in q {
        t += f(x);
    }
    return t;
}

fn doubled(x: i64) -> i64 {
    return 2 * x;
}

/// The fewest steps from S to G, moving up, down, left or right through '.', or -1.
fn shortest() -> i64 {
    var seen: [[bool; 5]; 4] = [[false; 5]; 4];
    var queue: deque[(i64, i64, i64); 20] = [(0, 0, 0)];
    seen[0][0] = true;
    while len(queue) > 0 limit 20 {
        let (r, c, d): (i64, i64, i64) = pop_front(mut queue);
        if GRID[r][c] == 'G' {
            return d;
        }
        for (dr, dc) in [(1, 0), (-1, 0), (0, 1), (0, -1)] {
            let nr: i64 = r + dr;
            let nc: i64 = c + dc;
            if nr >= 0 and nr < 4 and nc >= 0 and nc < 5 and GRID[nr][nc] != '#' and not seen[nr][nc] {
                seen[nr][nc] = true;
                push(mut queue, (nr, nc, d + 1));
            }
        }
    }
    return -1;
}

fn main() {
    var q: deque[i64; 4] = START;
    push_front(mut q, 0);
    push(mut q, 3);
    print(q, " ", len(q), " ", cap(q), " ", first(q), " ", last(q));
    // Round the ring: the front moves on, and the values that follow wrap to its start.
    for i in 4..9 {
        let gone: i64 = pop_front(mut q);
        push(mut q, i);
        print(gone, " -> ", q, " ", q[0], " ", q[3]);
    }
    q[1] = 50;
    for x in mut q {
        x += 1;
    }
    for i, x in rev q {
        print(i, " ", x);
    }
    let back: i64 = pop(mut q);
    print(contains(q, 51), " ", contains(q, 5), " ", back, " ", q, " ", sum_all(q, doubled));
    let saved: deque[i64; 4] = q;
    clear(mut q);
    push_front(mut q, 9);
    print(q, " ", saved, " ", saved == q, " ", compare(saved, q), " ", to_json(saved));
    var w: Window = Window(last: [], total: 0);
    for x in [5, 1, 4, 2, 8] {
        slide(mut w, x);
    }
    let read: Option<Window> = from_json("{\"last\": [7, 7], \"total\": 14}");
    print(w, " ", read == Option.Some(Window(last: [7, 7], total: 14)));
    var many: list[deque[str[2]; 2]; 3] = [["b"], ["a", "c"], ["a"]];
    sort(mut many);
    print(many, " ", shortest());
}

test "an empty deque cannot pop" traps R0012 {
    var q: deque[i64; 2] = [];
    pop_front(mut q);
}

test "a full deque cannot take more" traps R0004 {
    var q: deque[i64; 2] = [1, 2];
    push_front(mut q, 0);
}
