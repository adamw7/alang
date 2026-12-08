// expect: E0209
// A host fn is answered while the program runs: a constant cannot call it.
host fn rate() -> i64;
const N: i64 = rate();
fn main() { print(N); }
