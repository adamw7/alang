// expect: W0313
fn size(n: i64, s: str[8]) -> i64 {
    if n > 10 {
        return 3;
    } else if n > 5 {
        return 2;
    } else if n > 10 {
        return 1;
    } else if len(s) == 2 and s[0] == 'a' {
        return 4;
    } else if len(s) == 2 and s[0] == 'b' {
        return 5;
    } else if len(s) == 2 and s[0] == 'a' {
        return 6;
    }
    return if n == 1 then 1 else if n == 2 then 2 else if n == 1 then 3 else 4;
}

fn main() {
    print(size(1, "ab"));
}
