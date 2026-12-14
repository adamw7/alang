// expect: E0202 E0202 E0202 E0202
fn main() {
    print(re_match("ab", r"(?=(a))ab"));
    print(re_match("ab", r"(?=a(?!b))ab"));
    print(re_match("abab", r"(ab)\2"));
    print(re_match("Ab", r"(?i)ab"));
}
