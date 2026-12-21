// Imported by tests/run/loop_copy_changed.al.
fn add_all(xs: mut list[i64; _], n: i64) {
    for x in mut xs {
        x += n;
    }
}
