// expect: E0001
const MAX: i64 = 3;

fn main() {
    var i: i64 = 0;
    while i < MAX {
        i += 1;
    }
}
