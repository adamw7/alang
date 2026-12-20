// expect: E0901
// A variable set from known values is followed through straight-line code: what each statement leaves in it,
// a builtin that changes it included, is known until a branch, loop or call of a function might change it.
fn main() {
    var s: str[4] = "abc";
    append(mut s, "de");
    var stack: list[i64; 2] = [];
    let top: i64 = pop(mut stack);
    var full: list[i64; 1] = [1];
    push(mut full, 2);
    var n: u8 = 250;
    n += 10;
    var m: map[i64, i64; 1] = [];
    m[1] = 1;
    m[2] = 2;
    print(s, top, full, n, m);
}
