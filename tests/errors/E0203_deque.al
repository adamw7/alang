// expect: E0201 E0203
// A deque changes at its ends; a list adds at the front with insert, and [v; n] cannot fill a deque.
fn main() {
    var q: deque[i64; 4] = [3, 1];
    var xs: list[i64; 4] = [1];
    push_front(mut xs, 0);
    insert(mut q, 0, 5);
    sort(mut q);
    print(index_of(q, 1));
    let full: deque[i64; 4] = [0; 4];
    let big: deque[i64; 2] = [1, 2, 3];
    print(q, xs, full, big);
}
