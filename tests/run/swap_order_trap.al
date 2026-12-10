// swap evaluates both positions before it checks either: the division traps first, on both backends.
fn main() {
    var xs: list[i64; 4] = [1, 2];
    let zero: i64 = 0;
    swap(mut xs, 5, 1 / zero);
}
