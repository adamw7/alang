// expect: E0203
fn main() {
    let r: Result<i64, str[8]> = Result.Ok(1);
    print(ok_or(r, "none"));
}
