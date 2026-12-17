// expect: E0201
fn starts_with_a(s: str[8]) -> bool {
    return len(s) > 0 and s[0] == "a";
}
