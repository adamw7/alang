// expect: E0205
fn main() {
    var seen: i64 = 0;
    print(count_if([1, 2, 3], fn(x: i64) -> bool {
        seen += 1;
        return x > seen;
    }));
}
