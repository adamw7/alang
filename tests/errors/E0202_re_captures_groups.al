// expect: E0202
fn main() {
    let m: Option<list[str[8]; 2]> = re_captures("2026-12", r"(\d+)-(\d+)");
    print(m);
}
