// expect: E0301
fn main() {
    print(count_if([1, 2], fn(x: i64) -> bool {
        if x > 1 {
            return true;
        }
    }));
}
