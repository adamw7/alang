// expect: E0001
fn has(m: map[str[8], i64; 4]) -> bool {
    return "a" in m;
}
