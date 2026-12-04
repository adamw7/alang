// expect: E0215
// Two calls with `mut` arguments in one statement: the hints suggest a different name for each, so that
// following both does not declare one name twice.
fn main() {
    var rng: u64 = 42;
    print(random_int(mut rng, 1, 6), " ", random_u64(mut rng), " ", random_f64(mut rng));
}
