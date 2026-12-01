// expect: E0102 E0215
// Two fixes start at `println`: E0102 renames it, and E0215 inserts the line that takes the call out above it.
// `alang fix` makes both, the insertion first.
fn main() {
    var xs: list[i64; 4] = [1, 2];
    println(pop(mut xs));
}
