// expect: E0202
fn main() {
    print(re_group(r"(?<year>\d{4})-(?<month>\d\d)", "day"));
}
